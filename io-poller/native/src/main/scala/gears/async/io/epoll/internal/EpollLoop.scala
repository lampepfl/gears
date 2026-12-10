package gears.async.io.epoll.internal

import gears.async.io.posix.PosixErr.cError

import java.io.IOException
import scala.scalanative.linux.epoll
import scala.scalanative.linux.eventfd
import scala.scalanative.posix.errno as posixErrno
import scala.scalanative.posix.time.timespec
import scala.scalanative.posix.timeOps.*
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Custom `epoll` FFI bindings not provided by posixlib in the form needed here: a non-`@blocking` `epoll_wait` for
  * zero-timeout polls without GC safepoint transitions (see `gears.async.io.posix.Unblocked`), and `epoll_pwait2` for
  * nanosecond timeouts (Linux 5.11+, glibc 2.35+).
  */
@extern
private[epoll] object EpollUnblocked {
  def epoll_wait(epfd: CInt, events: CVoidPtr, maxevents: CInt, timeoutMillis: CInt): CInt = extern

  def read(fildes: CInt, buf: CVoidPtr, nbyte: CSize): CSSize = extern

  def write(fildes: CInt, buf: CVoidPtr, nbyte: CSize): CSSize = extern

  @blocking
  def epoll_pwait2(epfd: CInt, events: CVoidPtr, maxevents: CInt, timeout: Ptr[timespec], sigmask: CVoidPtr): CInt =
    extern
}

/** Low-level Linux `epoll` and `eventfd` wrapper over `scala.scalanative.linux.epoll`. Event buffers are opaque and
  * accessed through this object's accessors.
  */
object EpollLoop {

  opaque type EventQueue = Ptr[Byte]

  private val eventSize = epoll.scalanative_epoll_event_size()

  // What the calls are told and the events say, each read from the system's headers once.
  private val Add = epoll.EPOLL_CTL_ADD
  private val Modify = epoll.EPOLL_CTL_MOD
  private val Delete = epoll.EPOLL_CTL_DEL
  private val In = epoll.EPOLLIN
  private val Out = epoll.EPOLLOUT
  private val ReadHangUp = epoll.EPOLLRDHUP
  private val EdgeTriggered = epoll.EPOLLET

  /** Epoll flags waking readers: readable data, peer half-close (`EPOLLRDHUP`), hang-up, or error. */
  private val Readable = In | ReadHangUp | epoll.EPOLLHUP | epoll.EPOLLERR

  /** Epoll flags waking writers: writable space, hang-up, or error. */
  private val Writable = Out | epoll.EPOLLHUP | epoll.EPOLLERR

  def open(): Int = {
    val ep = epoll.epoll_create1(epoll.EPOLL_CLOEXEC)
    if ep < 0 then throw new IOException(s"Failed to open an epoll instance: ${cError()}")
    ep
  }

  /** Creates a non-blocking, close-on-exec `eventfd` made readable by `signal` until cleared by `drain`. */
  def openEventFd(): Int = {
    val fd = eventfd.eventfd(0.toUInt, eventfd.EFD_CLOEXEC | eventfd.EFD_NONBLOCK)
    if fd < 0 then throw new IOException(s"Failed to open an eventfd: ${cError()}")
    fd
  }

  def close(fd: Int): Unit = unistd.close(fd): Unit

  /** Allocates an `EventQueue` buffer holding up to `nevents` events in `zone`. */
  def allocateQueue(nevents: Int)(using zone: Zone): EventQueue = {
    require(nevents > 0, "Event buffer capacity must be positive")
    alloc[Byte](eventSize * nevents.toCSize)
  }

  private def control(ep: Int, op: Int, fd: Int, events: Int): Int = {
    val event = stackalloc[Byte](eventSize)
    epoll.scalanative_epoll_event_set(event, 0, events.toUInt, fd.toULong)
    epoll.epoll_ctl(ep, op, fd, event)
  }

  private def interest(read: Boolean, write: Boolean): Int =
    (if read then In | ReadHangUp else 0) | (if write then Out else 0) | EdgeTriggered

  /** Adds an edge-triggered epoll registration for `fd` (read, write, or both); triggers immediately if already
    * ready.
    */
  def add(ep: Int, fd: Int, read: Boolean, write: Boolean): Unit =
    if control(ep, Add, fd, interest(read, write)) < 0 then
      throw new IOException(s"Failed to register descriptor $fd: ${cError()}")

  /** Updates the edge-triggered interest flags for `fd`, re-arming notifications if already ready. */
  def modify(ep: Int, fd: Int, read: Boolean, write: Boolean): Unit =
    if control(ep, Modify, fd, interest(read, write)) < 0 then
      throw new IOException(s"Failed to change descriptor $fd's registration: ${cError()}")

  /** Best-effort `modify` that ignores errors when `fd` was already closed and removed from epoll. */
  def modifyIfOpen(ep: Int, fd: Int, read: Boolean, write: Boolean): Unit =
    control(ep, Modify, fd, interest(read, write)): Unit

  /** Best-effort removal of `fd`'s epoll registration. */
  def deleteIfOpen(ep: Int, fd: Int): Unit = control(ep, Delete, fd, 0): Unit

  /** Registers an `eventfd` with level-triggered `EPOLLIN` so it remains ready until drained. */
  def addEventFd(ep: Int, fd: Int): Unit =
    if control(ep, Add, fd, In) < 0 then throw new IOException(s"Failed to register an eventfd: ${cError()}")

  /** Signals the `eventfd` (making it readable); returns `true` on success or if the counter is already saturated. */
  def signal(fd: Int): Boolean = {
    val one = stackalloc[CUnsignedLongLong]()
    !one = 1.toULong
    EpollUnblocked.write(fd, one, 8.toCSize) >= 0 || posixErrno.errno == posixErrno.EAGAIN
  }

  /** Drains the `eventfd` counter so it stays non-readable until signaled again. */
  def drain(fd: Int): Unit = {
    val count = stackalloc[CUnsignedLongLong]()
    EpollUnblocked.read(fd, count, 8.toCSize): Unit
  }

  private def polled(count: Int): Int =
    if count >= 0 then count
    else if posixErrno.errno == posixErrno.EINTR then 0
    else throw new IOException(s"Failed to poll events: ${cError()}")

  /** Non-blocking zero-timeout poll using the non-`@blocking` binding (no GC transition). */
  def pollNow(ep: Int, events: EventQueue, nEvents: Int): Int =
    polled(EpollUnblocked.epoll_wait(ep, events, nEvents, 0))

  /** Polls until there is an event. */
  def pollForever(ep: Int, events: EventQueue, nEvents: Int): Int =
    polled(epoll.epoll_wait(ep, events, nEvents, -1))

  /** Polls for up to `nanos` nanoseconds. */
  def pollTimeout(ep: Int, events: EventQueue, nEvents: Int, nanos: Long): Int = {
    val limit = stackalloc[timespec]()
    limit.tv_sec = (nanos / 1_000_000_000L).toInt
    limit.tv_nsec = (nanos % 1_000_000_000L).toInt
    polled(EpollUnblocked.epoll_pwait2(ep, events, nEvents, limit, null))
  }

  /** File descriptor associated with the event at `index`. */
  def fd(events: EventQueue, index: Int): Int = {
    val data = stackalloc[CUnsignedLongLong]()
    epoll.scalanative_epoll_event_get(events, index, null, data)
    (!data).toInt
  }

  private def bits(events: EventQueue, index: Int): Int = {
    val value = stackalloc[CUnsignedInt]()
    epoll.scalanative_epoll_event_get(events, index, value, null)
    (!value).toInt
  }

  /** Returns whether the event at `index` indicates read readiness, EOF, hang-up, or error. */
  def isReadable(events: EventQueue, index: Int): Boolean = (bits(events, index) & Readable) != 0

  /** Returns whether the event at `index` indicates write readiness, hang-up, or error. */
  def isWritable(events: EventQueue, index: Int): Boolean = (bits(events, index) & Writable) != 0
}
