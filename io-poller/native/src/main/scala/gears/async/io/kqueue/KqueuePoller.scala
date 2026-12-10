package gears.async.io.kqueue

import gears.async.io.eventpolling.EventPoller
import gears.async.io.kqueue.internal.KqueueLoop
import gears.async.io.shareable.ReadinessOp

import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** macOS/FreeBSD `EventPoller` backed by `kqueue`, registering separate read and write filters per descriptor. */
trait KqueuePoller(maxEvents: Int) extends EventPoller {

  protected final def queueName: String = "kqueue"

  private val kq = KqueueLoop.open()

  private val zone = Zone.open()

  val events = KqueueLoop.allocateQueue(maxEvents)(using zone)

  private val WakeEvent = 0.toUSize
  KqueueLoop.createAndRegisterEvents(kq, 1) { events =>
    KqueueLoop.addUser(events(0), WakeEvent) // edge-triggered, registered once
  }

  /** Per-worker `EVFILT_USER` event triggered inline during non-blocking polls so `kevent` always has an event to
    * return immediately. On macOS, a zero-timeout `kevent` with no pending events takes ~12us vs <1us when an event is
    * ready; this marker event is ignored during dispatch.
    */
  private val PollMarker = 1.toUSize
  KqueueLoop.createAndRegisterEvents(kq, 1) { events =>
    KqueueLoop.addUser(events(0), PollMarker)
  }
  private val markerTrigger = KqueueLoop.allocateQueue(1)(using zone)
  KqueueLoop.triggerUser(markerTrigger(0), PollMarker)

  /** Adds an edge-triggered filter for a newly watched direction or removes a dropped direction without disturbing the
    * other direction. Ignores errors when `certain` is `false` (e.g., descriptor already closed).
    */
  protected final def watch(fd: Int, before: Int, after: Int, certain: Boolean): Unit = {
    val came = after & ~before
    val went = before & ~after
    if (came & EventPoller.Read) != 0 then register(fd, read = true)
    if (came & EventPoller.Write) != 0 then register(fd, read = false)
    if (went & EventPoller.Read) != 0 then KqueueLoop.deleteFileIfOpen(kq, fd, read = true): Unit
    if (went & EventPoller.Write) != 0 then KqueueLoop.deleteFileIfOpen(kq, fd, read = false): Unit
  }

  private def register(fd: Int, read: Boolean): Unit =
    KqueueLoop.createAndRegisterEvents(kq, 1) { changes =>
      KqueueLoop.addFile(changes(0), fd, read, clear = true)
    }

  /** Returns the byte count reported in `event.data`, or `ReadinessOp.Unknown` if `event` also signals EOF or an error
    * (since no further readiness events will follow).
    */
  private def available(event: KqueueLoop.Event): Long =
    if KqueueLoop.isEOF(event) || KqueueLoop.isError(event) then ReadinessOp.Unknown
    else KqueueLoop.data(event).toLong

  protected final def report(index: Int): Unit = {
    val event = events(index)
    // A wake-up, or the marker, has nothing to hand over: the worker looks at its inbox and timers after the poll.
    if KqueueLoop.isReadEvent(event) then dispatch(KqueueLoop.fileIdent(event), read = true, available(event))
    else if KqueueLoop.isWriteEvent(event) then dispatch(KqueueLoop.fileIdent(event), read = false, available(event))
  }

  protected final def trigger(): Unit =
    KqueueLoop.createAndRegisterEvents(kq, 1)(events => KqueueLoop.triggerUser(events(0), WakeEvent))

  /** Non-blocking poll using the `PollMarker` trigger so it returns immediately while the worker has pending work. */
  protected final def lookNow(): Int = pollKqueue(0)

  /** Pre-sleep zero-timeout poll without the marker trigger, leveraging macOS's brief empty-poll delay (~12us) to catch
    * imminent events more cheaply than parking the thread.
    */
  override protected final def lookBeforeWaiting(): Int = pollBriefly()

  protected final def waitFor(timeout: Long): Int = pollKqueue(timeout)

  /** Zero-timeout pre-sleep poll into `events` without triggering `PollMarker` (see `KqueueLoop.pollEventsBriefly`).
    * Returns the number of events retrieved.
    */
  protected def pollBriefly(): Int = KqueueLoop.pollEventsBriefly(kq, events, maxEvents)

  /** Polls the kqueue into `events`: non-blocking with `PollMarker` if `timeout == 0`, waiting up to `timeout`
    * nanoseconds if positive, or blocking indefinitely if negative. Returns the number of events retrieved.
    */
  protected def pollKqueue(timeout: Long): Int =
    if timeout == 0 then KqueueLoop.pollEventsNow(kq, markerTrigger, events, maxEvents)
    else if timeout > 0 then
      KqueueLoop.pollEventsTimeout(
        kq,
        events,
        maxEvents,
        (timeout / 1_000_000_000L).toInt,
        (timeout % 1_000_000_000L).toInt
      )
    else KqueueLoop.pollEventsForever(kq, events, maxEvents)

  protected final def closeQueue(): Unit =
    try KqueueLoop.close(kq)
    finally zone.close()
}
