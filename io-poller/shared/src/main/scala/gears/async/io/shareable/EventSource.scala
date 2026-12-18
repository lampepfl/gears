package gears.async.io.shareable

import gears.async.Cancellable
import gears.async.io.shareable.TimerHeap.TimerSource

/** Reports handle readiness (for example, a worker's kqueue or epoll instance) to handles and their operations. It is
  * also a `TimerSource`: an operation waiting on a handle registers its timeout on the same source listening for that
  * handle, so one thread handles both readiness events and timeout expiration.
  */
trait EventSource extends TimerSource {

  /** The handle type this source can monitor (its backend's handle type). Each handle declares the compatible event
    * source type via `ReadinessHandle.Source`, guaranteeing at compile time that a source is only given handles it
    * supports.
    */
  type Handle <: ReadinessHandle

  /** Starts monitoring `handle` for read (`read = true`) or write (`read = false`) readiness. From this point on, this
    * source delivers edge-triggered readiness notifications (and notifies immediately if already ready). Called once
    * while this source remains the listener, from `HandleReadiness.registerWaiter`, on this source's thread.
    */
  def startListening(handle: Handle, read: Boolean): Unit

  /** Stops monitoring `handle` for read (`read = true`) or write (`read = false`) readiness. Called on this source's
    * thread by the handle, from `HandleReadiness.report`.
    */
  def stopListening(handle: Handle, read: Boolean): Unit = ()

  /** Thread-safe: asks this source to report `handle` as ready for reads or writes on this source's own thread, just as
    * if detected by its own poller. Used for handles whose readiness must be detected externally (see
    * `AbstractReadinessHandle.waiterWaits`). No-op if this source has no thread of its own.
    */
  def reportLater(handle: Handle, read: Boolean): Unit = ()

  /** Thread-safe: schedules `body` to run on this source's own thread after `nanos` nanoseconds.
    *
    * Cancelling before the scheduled time prevents `body` from running.
    */
  final def runAfter(nanos: Long, body: Runnable): Cancellable =
    val timer = makeSchedule(nanos, body)
    addTimer(timer)
    timer

  /** Creates a cancellable timer (unscheduled) that upon firing will run `body` unless cancelled.
    */
  protected def makeSchedule(nanos: Long, body: Runnable): Timer & Cancellable

  /** The `HandleOwner` of the run this source belongs to: handles opened by its operations are registered here, and
    * operations verify handle ownership against it.
    */
  def handleOwner: HandleOwner

  /** Notifies this source that `handle` is closing so any internal lookup state is removed before its descriptor is
    * released.
    */
  def forgetHandle(handle: Handle): Unit = ()
}

/** An operation waiting for handle readiness, as held by `HandleReadiness` and woken by an `EventSource`. */
trait ReadinessOp:

  /** Whether the operation already has an outcome and is no longer waiting, even if its performer has not yet cleared
    * it.
    */
  def settled: Boolean

  /** Attempts to claim this operation for the worker reporting its handle ready. Called only by
    * `HandleReadiness.report` while the operation is still registered and holding the same lock under which a performer
    * clears it, preventing the performer from leaving and reusing the operation concurrently.
    */
  def claimAtReady(): Boolean

  /** Retries the operation's work on the reporting event source's thread after `claimAtReady`.
    *
    * This method does not claim work on the handle itself—the caller prevents concurrent close (for `SingleWaiter` by
    * holding the direction's lock, which close waits on; for `WaiterQueue` by claiming work on the handle directly).
    *
    * @return
    *   - the byte count moved if this settled the operation,
    *   - `Readiness.Blocked` if the handle was not actually ready (leaving the operation claimed and still registered
    *     until `releaseReady`), or
    *   - `Readiness.SettledOtherwise` if the operation was settled without performing work (e.g., cancelled or failed).
    */
  def readyWakeup(): Readiness

  /** Releases the claim acquired by `claimAtReady`; returns `true` if the operation is still waiting. */
  def releaseReady(): Boolean

  /** Called after `claimAtReady` instead of `readyWakeup` to fail the operation with `failure` without retrying work.
    */
  def failReady(failure: Throwable): Unit

  /** Notifies this operation that its handle is closing, failing it with a closed-channel error. */
  def handleClosing(): Unit

object ReadinessOp:

  /** Sentinel for `HandleReadiness.report` when the source cannot report how many bytes are available, or when the
    * event also signals EOF or an error with no further reports to follow.
    */
  inline val Unknown = Long.MaxValue

/** Per-direction (read or write) readiness state for a handle, tracking waiting [[ReadinessOp]]s and the
  * [[EventSource]] monitoring it.
  *
  * Each instance is guarded by its own monitor, and a handle has one per direction so readers and writers never contend
  * on each other.
  *
  * There are two implementations matching the two operation models (see [[gears.async.io.ByteStreams ByteStreams]]):
  *   - [[SingleWaiter]]: allows at most one waiting operation at a time and rejects a second (used for stream reads and
  *     writes).
  *   - [[WaiterQueue]]: queues concurrent waiting operations in FIFO order (used for listener accepts and datagram
  *     receives/sends, where each operation processes a discrete item).
  *
  * Each handle selects the mode per direction via [[AbstractReadinessHandle.queuesWaiters]].
  *
  * @tparam S
  *   the [[EventSource]] type compatible with `handle`.
  * @param handle
  *   the handle whose readiness is tracked.
  * @param read
  *   `true` for the read direction, `false` for the write direction.
  */
sealed abstract class HandleReadiness[S <: EventSource] private[shareable] (
    protected val handle: AbstractReadinessHandle { type Source >: S },
    protected val read: Boolean
) {

  /** Returns whether an incoming operation (having just read `tick`) should wait immediately without attempting work
    * first: `true` if the handle is known to be drained (retrying would just block again) or if other operations are
    * already queued ahead of it.
    */
  def waitsWithoutTrying(tick: Int): Boolean

  /** Registers `op` as a waiter on this handle if accepted.
    *
    * @param op
    *   the operation to register as a waiter.
    * @param sinceTick
    *   the `tick` observed before the caller attempted work (or skipped attempting because `waitsWithoutTrying` was
    *   `true`).
    * @param tried
    *   whether `op` already attempted work after reading `sinceTick` and found the handle not ready.
    * @param self
    *   the caller's event source, attached via `startListening` if no listener is attached yet.
    * @return
    *   the event source listening for the handle, or `null` (without registering `op`) if the handle may now be
    *   ready—either reported ready since `sinceTick` or never tried—signaling the caller to retry.
    * @throws java.lang.IllegalArgumentException
    *   if the handle does not accept `op` as a waiter.
    */
  def registerWaiter(op: ReadinessOp, sinceTick: Int, tried: Boolean, self: S): S | Null

  /** Removes `op` from this handle's waiters; returns `true` if it was registered. Fast-paths when `op` is not waiting.
    */
  def clearWaiter(op: ReadinessOp): Boolean

  /** Handles a readiness report from `source` for `available` bytes (or `ReadinessOp.Unknown`). Claimable waiters retry
    * their work immediately on `source`'s thread and are removed once settled; any waiter that still blocks stays
    * registered. After too many consecutive reports with no waiters, the handle detaches from `source` via
    * `stopListening`, allowing the next waiter's worker to become the listener. Reports from sources other than the
    * current listener are ignored.
    */
  def report(source: EventSource, available: Long): Unit

  /** Returns whether any operation is currently waiting on this handle. */
  def isWaitedOn: Boolean

  /** Fails all currently waiting operations when the handle closes. */
  private[shareable] def failWaiters(): Unit

  /** The event source currently monitoring this handle: initialized to the first source an operation waits on and kept
    * while operations continue waiting (see `AbstractReadinessHandle.idleReportsLimit`), so only this source is woken
    * for the handle.
    */
  protected var listener: S | Null = null

  /** Monotonic counter incremented on each readiness report from the listener. */
  @volatile protected var reports = 0

  /** The `reports` tick at which the handle was last known to be drained (not ready). The handle is still known to be
    * drained only if `drainedTick == reports`; any other value (initially or after detaching the listener) means its
    * readiness is unknown.
    */
  @volatile protected var drainedTick = -1

  /** Consecutive readiness reports received with no waiting operation. */
  private var idleReports = 0

  /** Clears the drained state when no listener is attached, since no readiness reports will advance `reports`. */
  protected final def forgetDrained(): Unit = drainedTick = reports - 1

  /** Current readiness report count; read before attempting work and passed to `registerWaiter`. */
  final def tick: Int = reports

  /** Returns whether the handle is known to be drained (nothing to read or no room to write) as of a recently read
    * `tick`. This holds when the previous attempt blocked or an operation consumed all reported bytes, and remains
    * valid only while a listener is attached (any new readiness report advances `reports`).
    */
  final def drainedAt(tick: Int): Boolean = drainedTick == tick

  /** Must be called under the lock: attaches `self` as the listener if none is set, returning `true` if the caller
    * should invoke `startListening`.
    */
  protected final def listenWith(self: S): Boolean =
    if listener == null then
      listener = self
      true
    else false

  /** Calls `startListening` on the newly attached listener `self` outside the lock. If registration fails, runs `undo`
    * under the lock to roll back the waiter registration and clears the listener.
    */
  protected final def startListening(self: S)(undo: => Unit): Unit =
    try handle.listenedForBy(self, read)
    catch
      case failure: Throwable =>
        synchronized {
          if listener eq self then listener = null
          forgetDrained()
          undo
        }
        throw failure

  /** Must be called under the lock when a report arrives with no waiter. Returns `true` if `idleReportsLimit` was
    * exceeded and the listener was cleared (the caller must then call `stopListening` outside the lock).
    */
  protected final def idleReport(): Boolean =
    val idle = idleReports + 1
    val stop = idle >= handle.idleReportsLimit
    idleReports = if stop then 0 else idle
    if stop then
      listener = null
      forgetDrained()
    stop

  /** Must be called under the lock when a report finds a waiting operation; resets the idle report counter. */
  protected final def busyReport(): Unit = if idleReports != 0 then idleReports = 0

  /** Returns whether `source` is currently listening for this handle. */
  final def listenedBy(source: EventSource): Boolean = synchronized(listener eq source)

  /** Returns the current listener, or `null` if none is attached. */
  final def currentListener: S | Null = synchronized(listener)

  /** Notifies the current listener (if any) to forget this handle when closing. */
  private[shareable] final def forgetListener(): Unit =
    val listening = synchronized(listener)
    if listening != null then handle.forgottenBy(listening.nn)
}

/** Single-direction readiness state for a stream, allowing at most one waiting operation at a time. */
private[shareable] final class SingleWaiter[S <: EventSource](
    handle: AbstractReadinessHandle { type Source >: S },
    read: Boolean
) extends HandleReadiness[S](handle, read) {

  /** The currently waiting operation, if any. Read without the lock in `clearWaiter` for a fast no-op check. */
  @volatile private var waiter: ReadinessOp | Null = null

  def waitsWithoutTrying(tick: Int): Boolean = drainedTick == tick

  def isWaitedOn: Boolean = waiter != null

  def registerWaiter(op: ReadinessOp, sinceTick: Int, tried: Boolean, self: S): S | Null = {
    var start = false
    val listening: S | Null = synchronized {
      if !handle.acceptsWaiter(read, op, waiter) then
        throw new IllegalArgumentException(s"A ${if read then "read" else "write"} is already pending on this handle")
      // The listener may be another thread's, and have reported the handle ready, to no waiter, after the attempt.
      if reports != sinceTick then null
      else
        waiter = op
        start = listenWith(self)
        // The op waits because the handle was not ready at this tick: so the next need not try before the next.
        drainedTick = sinceTick
        listener
    }
    // No report can come before this, and a second op to wait meanwhile is refused, as this one is the waiter.
    if start then startListening(self)(if waiter eq op then waiter = null)
    if listening != null then handle.waiterWaits(read, listening.nn)
    listening
  }

  def clearWaiter(op: ReadinessOp): Boolean =
    // Looked at first without the lock: an op done by its handle's listener was taken out by `report`, and only its
    // own performer, here, puts it in.
    if waiter ne op then false
    else
      // Under the lock, which `report` claims under: see `ReadinessOp.claimAtReady`.
      synchronized {
        val held = waiter eq op
        if held then waiter = null
        held
      }

  /** Runs entirely under this monitor: claims the waiting operation, executes its work, and clears it as waiter.
    * Because the lock is held during work (and close acquires this lock in `failWaiters`), no separate handle work
    * claim is needed, and reports arriving after close begins are ignored. If the operation consumes all `available`
    * bytes, the handle is marked drained until the next report.
    */
  def report(source: EventSource, available: Long): Unit = {
    var stopping: S | Null = null
    synchronized {
      // A report from a source that has stopped listening, already on its way, is not this listener's: ignored.
      val listening = listener
      if listening eq source then
        reports += 1
        val op = waiter
        if op == null then { if idleReport() then stopping = listening }
        else
          busyReport()
          if handle.getState == HandleState.OpenState && op.claimAtReady() then
            val moved = op.readyWakeup()
            if moved.isBlocked then
              // If a cancel settles the op as its claim is given back, its performer clears it.
              op.releaseReady(): Unit
            else
              waiter = null
              // All that was there as the source took its report: whatever comes after it is reported anew, so until
              // then there is nothing, and the next op need not look. Not at the end of a stream, where nothing was
              // moved, since no report follows it.
              if moved.took(available) then drainedTick = reports
    }
    if stopping != null then handle.noLongerListenedForBy(stopping.nn, read)
  }

  /** Fails the waiting operation under the lock, waiting for any in-flight `report` work to finish and preventing
    * subsequent reports from running work.
    */
  private[shareable] def failWaiters(): Unit =
    val op = synchronized(waiter)
    if op != null then op.handleClosing()
}

/** Single-direction readiness state for handles whose operations take turns in FIFO order (listeners and datagram
  * sockets). An operation arriving while others are waiting joins the back of the queue without attempting work first
  * so it cannot overtake earlier waiters; if the queue is empty, it attempts work immediately and queues at the head if
  * not ready.
  *
  * Readiness reports serve the queue from the head on the listener's thread until the handle blocks again or the queue
  * empties. Unlike `SingleWaiter`, work runs outside the lock (so concurrent futures can enqueue/dequeue, and accepts
  * can perform syscalls and allocate handles); each operation is dequeued and claimed under the lock, then executed
  * outside it while holding a handle work claim to prevent concurrent close.
  */
private[shareable] final class WaiterQueue[S <: EventSource](
    handle: AbstractReadinessHandle { type Source >: S },
    read: Boolean
) extends HandleReadiness[S](handle, read) {

  private val queue = new java.util.ArrayDeque[ReadinessOp]

  /** Number of operations in the queue plus the one currently being served by `report` (if any). Written under the
    * lock; read without it for fast-path checks.
    */
  @volatile private var pending = 0

  def waitsWithoutTrying(tick: Int): Boolean = pending != 0 || drainedTick == tick

  def isWaitedOn: Boolean = pending != 0

  def registerWaiter(op: ReadinessOp, sinceTick: Int, tried: Boolean, self: S): S | Null = {
    var start = false
    val listening: S | Null = synchronized {
      // If other waiters are already pending, enqueue unconditionally: either the head waiter found the handle not
      // ready at the latest report, or an active `report` is draining the queue and will reach `op`.
      val known = pending != 0 || (reports == sinceTick && (tried || drainedTick == sinceTick))
      if !known then null
      else
        if pending == 0 then drainedTick = sinceTick
        queue.addLast(op)
        pending += 1
        start = listenWith(self)
        listener
    }
    if start then
      // Waiters enqueued behind `op` while `startListening` was running would be stranded if registration fails;
      // drain them in the rollback block and fail each with the same error.
      var stranded = WaiterQueue.NoOps
      try
        startListening(self) {
          if queue.remove(op) then pending -= 1
          if !queue.isEmpty() then
            stranded = queue.toArray(WaiterQueue.NoOps)
            queue.clear()
            pending -= stranded.length
        }
      catch
        case failure: Throwable =>
          stranded.foreach(other => if other.claimAtReady() then other.failReady(failure))
          throw failure
    if listening != null then handle.waiterWaits(read, listening.nn)
    listening
  }

  def clearWaiter(op: ReadinessOp): Boolean =
    if pending == 0 then false
    else
      synchronized {
        val held = queue.remove(op)
        if held then pending -= 1
        held
      }

  /** Must be called under lock: dequeues and claims the first claimable waiter (keeping it counted in `pending` while
    * served), dropping any already-settled waiters (e.g., timed out or cancelled). Returns `null` if the queue is empty
    * or the handle is closing (whose close fails remaining waiters).
    */
  private def takeClaimed(): ReadinessOp | Null =
    var taken: ReadinessOp | Null = null
    if handle.getState == HandleState.OpenState then
      while taken == null && !queue.isEmpty() do
        val op = queue.pollFirst()
        if op.claimAtReady() then taken = op
        else pending -= 1
    taken

  /** Executes the claimed `op`'s work while holding a handle work claim, returning the result of `readyWakeup`. If the
    * handle began closing after `op` was claimed, fails `op` with a closed-channel error instead.
    */
  private def serve(op: ReadinessOp): Readiness =
    val open =
      try
        handle.claimWork()
        true
      catch
        case closed: java.io.IOException =>
          op.failReady(closed)
          false
    if !open then Readiness.SettledOtherwise
    else
      try op.readyWakeup()
      finally handle.releaseWork()

  def report(source: EventSource, available: Long): Unit = {
    var stopping: S | Null = null
    var op: ReadinessOp | Null = null
    synchronized {
      val listening = listener
      if listening eq source then
        reports += 1
        if pending == 0 then { if idleReport() then stopping = listening }
        else
          busyReport()
          op = takeClaimed()
    }
    while op != null do
      val serving = op.nn
      val moved = serve(serving)
      synchronized {
        if moved.isBlocked then
          // Not ready any more: it waits on at the head, and so do those behind it, for the next report.
          queue.addFirst(serving)
          drainedTick = reports
          serving.releaseReady(): Unit
          op = null
        else
          pending -= 1
          op = takeClaimed()
      }
    if stopping != null then handle.noLongerListenedForBy(stopping.nn, read)
  }

  /** Fails all operations currently in the queue. Any operation currently being served by `report` holds a handle work
    * claim, which the close waits for.
    */
  private[shareable] def failWaiters(): Unit =
    val waiting = synchronized(queue.toArray(WaiterQueue.NoOps))
    waiting.foreach(_.handleClosing())
}

private[shareable] object WaiterQueue {
  val NoOps: Array[ReadinessOp] = new Array[ReadinessOp](0)
}
