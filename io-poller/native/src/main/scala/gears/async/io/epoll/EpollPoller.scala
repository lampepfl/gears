package gears.async.io.epoll

import gears.async.io.epoll.internal.EpollLoop
import gears.async.io.eventpolling.EventPoller
import gears.async.io.shareable.ReadinessOp

import java.io.IOException
import scala.scalanative.unsafe.Zone

/** Linux `EventPoller` backed by an `epoll` instance using edge-triggered registrations per file descriptor.
  *
  * Unlike kqueue (which maintains separate per-direction filters), epoll stores one registration per descriptor with
  * read/write interest bits added, modified, or deleted as directions change. Epoll does not report available byte
  * counts, so readiness reports pass `ReadinessOp.Unknown` and operations detect drainage by attempting I/O.
  */
trait EpollPoller(maxEvents: Int) extends EventPoller {

  protected final def queueName: String = "epoll"

  private val ep = EpollLoop.open()

  /** Level-triggered `eventfd` used to wake a blocked `epoll_wait`, drained whenever reported. */
  private val wakeFd =
    try
      val fd = EpollLoop.openEventFd()
      try
        EpollLoop.addEventFd(ep, fd)
        fd
      catch
        case failure: Throwable =>
          EpollLoop.close(fd)
          throw failure
    catch
      case failure: Throwable =>
        EpollLoop.close(ep)
        throw failure

  private val zone = Zone.open()
  private val events = EpollLoop.allocateQueue(maxEvents)(using zone)

  /** Updates the epoll registration for `fd`: adds on the first direction, modifies when adding/removing a direction
    * (re-reporting if ready), and deletes when no directions remain. Ignores errors when `certain` is `false` (e.g., if
    * closing `fd` already removed it).
    */
  protected final def watch(fd: Int, before: Int, after: Int, certain: Boolean): Unit = {
    val read = (after & EventPoller.Read) != 0
    val write = (after & EventPoller.Write) != 0
    if before == 0 then EpollLoop.add(ep, fd, read, write)
    else if after == 0 then EpollLoop.deleteIfOpen(ep, fd)
    else if certain then EpollLoop.modify(ep, fd, read, write)
    else EpollLoop.modifyIfOpen(ep, fd, read, write)
  }

  protected final def report(index: Int): Unit = {
    val fd = EpollLoop.fd(events, index)
    // A wake-up has nothing to hand over: the worker looks at its inbox and timers after the poll.
    if fd == wakeFd then EpollLoop.drain(wakeFd)
    else
      if EpollLoop.isReadable(events, index) then dispatch(fd, read = true, ReadinessOp.Unknown)
      if EpollLoop.isWritable(events, index) then dispatch(fd, read = false, ReadinessOp.Unknown)
  }

  protected final def trigger(): Unit =
    if !EpollLoop.signal(wakeFd) then throw new IOException("Failed to signal an eventfd")

  protected final def lookNow(): Int = pollEpoll(0)

  protected final def waitFor(timeout: Long): Int = pollEpoll(timeout)

  /** Polls into `events`: non-blocking if `timeout == 0`, waiting up to `timeout` nanoseconds if positive, or blocking
    * indefinitely if negative. Returns the number of events retrieved.
    */
  protected def pollEpoll(timeout: Long): Int =
    if timeout == 0 then EpollLoop.pollNow(ep, events, maxEvents)
    else if timeout > 0 then EpollLoop.pollTimeout(ep, events, maxEvents, timeout)
    else EpollLoop.pollForever(ep, events, maxEvents)

  protected final def closeQueue(): Unit = {
    EpollLoop.close(wakeFd)
    EpollLoop.close(ep)
    zone.close()
  }
}
