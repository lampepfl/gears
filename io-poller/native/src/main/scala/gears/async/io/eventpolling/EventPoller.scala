package gears.async.io.eventpolling

import gears.async.io.shareable.PoolSource
import gears.async.io.shareable.TimerHeap.TimerOp

import java.io.IOException

/** Base `EventSource` for Scala Native workers, backed by the platform event queue: `KqueuePoller` on macOS/FreeBSD and
  * `EpollPoller` on Linux.
  *
  * Implements the shared machinery for mapping file descriptors to handles, tracking watched directions, polling before
  * blocking, wake-ups, and permanent poll failure handling. Concrete subclasses supply OS-specific queue operations:
  * `watch`, `lookNow`, `lookBeforeWaiting`, `waitFor`, `report`, `trigger`, and `closeQueue`.
  */
trait EventPoller extends PoolSource {

  /** Timer type including all native event-polling operations. */
  type Timer >: EventPollingOp <: TimerOp

  /** Waitable handle type backed by an OS file descriptor. */
  type Handle = EventPollingWaitable

  // ---- what a poller says of its queue

  /** Human-readable queue name (e.g., `"kqueue"` or `"epoll"`) used in error messages. */
  protected def queueName: String

  /** Updates edge-triggered monitoring of `fd` from bitmask `before` to `after`.
    *
    * One direction changes per call; if `fd` is already ready, readiness is reported immediately.
    *
    * @param fd
    *   the file descriptor to update
    * @param before
    *   the previously watched direction bitmask (`0`, [[EventPoller.Read]], [[EventPoller.Write]], or both)
    * @param after
    *   the new direction bitmask (`0`, [[EventPoller.Read]], [[EventPoller.Write]], or both)
    * @param certain
    *   if `true`, throw on failure; if `false` (e.g., removing a watch from a descriptor that may already have closed),
    *   operate best-effort
    * @throws java.io.IOException
    *   if updating the OS event queue fails while `certain` is `true`
    */
  protected def watch(fd: Int, before: Int, after: Int, certain: Boolean): Unit

  /** Polls the queue without blocking (used when the worker still has pending work). Returns the event count. */
  protected def lookNow(): Int

  /** Pre-sleep poll called just before blocking; returns the event count. Defaults to `lookNow`, but subclasses may
    * override with a brief spin or cheaper check if beneficial.
    */
  protected def lookBeforeWaiting(): Int = lookNow()

  /** Waits on the queue for up to `timeout` nanoseconds (or indefinitely if negative). Returns the event count. */
  protected def waitFor(timeout: Long): Int

  /** Dispatches the event at `index` from the last poll via `dispatch` (ignoring internal wake-up events). */
  protected def report(index: Int): Unit

  /** Thread-safe: wakes a thread blocked in `waitFor`. */
  protected def trigger(): Unit

  /** Closes the event queue and any auxiliary wake-up descriptors. */
  protected def closeQueue(): Unit

  // ---- the worker's heap of timers

  /** Spin-lock flag guarding this worker's timer heap (see `BinaryTimerHeap.claimHeap`). */
  private val heapClaimed = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Acquires `heapClaimed` with a single CAS; under rare contention (almost all accesses are from the worker thread),
    * spins briefly for short critical sections before yielding between retries.
    */
  protected final def claimHeap(): Unit =
    if !heapClaimed.compareAndSet(false, true) then
      var tries = 0
      while !heapClaimed.compareAndSet(false, true) do
        tries += 1
        if tries < 64 then Thread.onSpinWait() else Thread.`yield`()

  protected final def releaseHeap(): Unit = heapClaimed.set(false)

  // ---- the handles listened for

  /** Guards `handles`, `watched`, and OS watch updates so concurrent registration, removal, and close for the same
    * descriptor are serialized.
    */
  private val handlesLock = new Object

  /** Maps file descriptor numbers to monitored handles. Read lock-free on the worker thread; racing with close can only
    * observe a closing handle, which has no active waiters.
    */
  @volatile private var handles = new Array[EventPollingWaitable | Null](64)

  /** Per-descriptor bitmask of currently watched directions (`Read`/`Write`). Guarded by `handlesLock`. */
  private var watched = new Array[Byte](64)

  /** Registers an edge-triggered watch for `handle` in the given direction (reporting immediately if already ready).
    * Stays registered until `stopListening` or descriptor close so subsequent waits need no syscalls.
    */
  override final def startListening(handle: EventPollingWaitable, read: Boolean): Unit = {
    val fd = handle.fd
    handlesLock.synchronized {
      if fd >= handles.length then
        val size = Math.max(fd + 1, 2 * handles.length)
        handles = java.util.Arrays.copyOf(handles, size)
        watched = java.util.Arrays.copyOf(watched, size)
      // A number met again is another descriptor's, whose watches went with the last to have it.
      val before = if handles(fd) eq handle then watched(fd).toInt else 0
      val after = before | (if read then EventPoller.Read else EventPoller.Write)
      handles(fd) = handle
      watch(fd, before, after, certain = true)
      watched(fd) = after.toByte
    }
  }

  /** Removes the watch for the given direction and clears `handles(fd)` once neither direction is watched. */
  override final def stopListening(handle: EventPollingWaitable, read: Boolean): Unit = {
    val fd = handle.fd
    handlesLock.synchronized {
      if fd < handles.length && (handles(fd) eq handle) then
        val before = watched(fd).toInt
        val after = before & ~(if read then EventPoller.Read else EventPoller.Write)
        if !closed && after != before then watch(fd, before, after, certain = false)
        watched(fd) = after.toByte
        if after == 0 then handles(fd) = null
    }
  }

  /** Removes `handle` from `handles` before its fd is closed so a future reused fd cannot match this handle. */
  override final def forgetHandle(handle: EventPollingWaitable): Unit = {
    val fd = handle.fd
    handlesLock.synchronized {
      if fd < handles.length && (handles(fd) eq handle) then
        handles(fd) = null
        watched(fd) = 0
    }
  }

  /** Dispatches a readiness event for `fd` to its handle's `HandleReadiness.report`, passing `available` bytes (or
    * `ReadinessOp.Unknown` when unknown).
    */
  protected final def dispatch(fd: Int, read: Boolean, available: Long): Unit = {
    val current = handles
    val handle = if fd < current.length then current(fd) else null
    if handle != null then handle.readiness(read).report(this, available)
  }

  // ---- waking, failing and closing

  /** Marked `true` right before closing the queue when the worker exits its loop. */
  @volatile private var closed = false

  /** Number of threads inside `trigger`; negative once the queue is being closed, after which no thread may enter.
    * `close` waits for the threads inside, because the descriptor that `trigger` writes to may be reused for another
    * file as soon as it is closed.
    */
  private val waking = new java.util.concurrent.atomic.AtomicInteger(0)

  /** Registers a thread as entering `trigger`. Returns `false` if the queue is being closed. */
  private def enterWaking(): Boolean = {
    var inside = waking.get()
    while inside >= 0 && !waking.compareAndSet(inside, inside + 1) do inside = waking.get()
    inside >= 0
  }

  /** Stops threads entering `trigger` and waits for those inside, which only make one system call. */
  private def endWaking(): Unit = {
    waking.addAndGet(Int.MinValue): Unit
    var tries = 0
    while waking.get() != Int.MinValue do
      tries += 1
      if tries < 64 then Thread.onSpinWait() else Thread.`yield`()
  }

  /** Wakes the worker (or unparks it if the queue was given up). Does nothing once the queue is closed. */
  final def wake(): Unit =
    if hasGivenUp then wakeWaiting()
    else if enterWaking() then
      try trigger()
      catch
        // The queue is failing: its worker is then between polls, not waiting in one, or is about to give it up.
        case _: IOException => wakeWaiting()
      finally waking.decrementAndGet(): Unit

  /** Consecutive failed poll attempts since the last successful poll (worker thread only). */
  private var pollFailures = 0

  /** Handles a non-`EINTR` poll failure. Retries up to `PollAttempts` times with brief backoff for transient failures,
    * then gives up permanently via `giveUp` / `pollerFailed` rather than spinning forever or silently rebuilding a
    * corrupted queue.
    */
  private def pollFailed(failure: IOException): Unit = {
    pollFailures += 1
    if pollFailures < EventPoller.PollAttempts then Thread.sleep(pollFailures.toLong) // a millisecond, then two
    else giveUp(new IOException(s"$queueName $id gave up after $pollFailures failed polls", failure))
  }

  /** Polls the OS event queue for readiness events and dispatches each via [[report]].
    *
    * Polls without blocking via [[lookNow]] when `!isEmpty()` or `deadlineTask` has already elapsed; otherwise probes
    * with [[lookBeforeWaiting]] before blocking in [[waitFor]] until `deadlineTask` or a [[wake]] call. Handles
    * `IOException` via `pollFailed`, and falls back to `waitWithoutQueue` after the queue has been given up.
    *
    * @param deadlineTask
    *   `System.nanoTime()` deadline to wait until, or a negative value for no deadline
    */
  protected final def waitForDeadline(deadlineTask: Long): Unit = {
    val now = System.nanoTime()
    // Wake-ups are consumed once, and worker turn budgets may leave pending work behind; when `!isEmpty()` (or a
    // deadline is already due), poll without blocking (`timeout = 0`) instead of waiting.
    val timeout =
      if !isEmpty() then 0L
      else if deadlineTask >= 0 then Math.max(deadlineTask - now, 0)
      else -1L
    val polled =
      if hasGivenUp then
        waitWithoutQueue(timeout)
        0
      else
        try
          val found =
            if timeout == 0 then lookNow()
            else
              // Probe non-blockingly first: under load events are often already ready, avoiding the GC safepoint
              // transition (see `Unblocked`) and thread sleep cost of `waitFor`.
              val ready = lookBeforeWaiting()
              if ready > 0 then ready else waitFor(timeout)
          pollFailures = 0
          found
        catch
          case failure: IOException =>
            pollFailed(failure)
            0
    var i = 0
    while i < polled do
      report(i)
      i += 1
  }

  override final def close(): Unit = {
    closed = true
    endWaking()
    // A queue that was given up may have nothing left to close.
    try closeQueue()
    catch case _: IOException if hasGivenUp => ()
  }
}

object EventPoller {

  /** Bit flags for watched directions on a file descriptor. */
  inline val Read = 1
  inline val Write = 2

  /** Maximum consecutive poll failures before permanently giving up on the queue. */
  private inline val PollAttempts = 3
}
