package gears.async.io.node.base

import gears.async.Async
import gears.async.Cancellable
import gears.async.io.shareable
import gears.async.io.shareable.HandleOwner

/** Type alias for `shareable.TimerHeap.TimerOp`. */
type TimerOp = shareable.TimerHeap.TimerOp

object Deadlines {

  /** Sentinel deadline representing no expiration (`Long.MaxValue`). */
  inline val Never = Long.MaxValue

  /** Adds `nanos` to `from`, saturating at `Never` to prevent overflow. */
  def deadlineAfter(from: Long, nanos: Long): Long =
    if nanos >= Never - from then Never else from + nanos
}

/** Singleton `EventSource`, `BinaryTimerHeap`, and `OpPerformer` for Node's single-threaded event loop. Acts as the
  * listener for all waitable handles and multiplexes all timers/timeouts onto a single heap (requiring no locking on
  * JS's single thread) so Node only needs one `setTimeout` for the earliest deadline.
  *
  * Invokes `rearm` only when the earliest deadline moves earlier or when the heap becomes empty, so short-lived
  * timeouts that complete before becoming earliest cost no Node timer calls.
  */
object NodeSource extends shareable.BinaryTimerHeap, shareable.EventSource, shareable.OpPerformer[NodeSource.type] {
  type Timer = TimerOp
  type Handle = WaitableHandle

  /** `HandleOwner` for the currently executing run. Because all runs share this singleton event source, `performing`
    * updates it before each operation starts; operations read and capture it before suspending.
    */
  def handleOwner: HandleOwner = current

  private var current: HandleOwner = new HandleOwner

  /** Sets the active `HandleOwner` before performing an operation for that run. */
  def performing(owner: HandleOwner): Unit = current = owner

  /** Unsupported on Node.js (single-threaded event loop has no blocking operations). */
  protected[io] def performBlocking(work: shareable.BackendOp.OffThread[NodeSource.type])(using Async): Unit =
    throw new UnsupportedOperationException("The Node.js backend has no op that blocks")

  /** Fast-paths already-due timers without registering them on the heap; otherwise delegates to
    * `super.performTimed`.
    */
  override protected[io] def performTimed(timed: shareable.BackendOp.Timed[NodeSource.type])(using Async): Unit =
    timed match {
      case timer: shareable.AbstractMakeTimerOp if timer.isDue                                      => ()
      case deadline: shareable.AbstractMakeDeadlineOp if deadline.deadline - System.nanoTime() <= 0 => ()
      case _ => super.performTimed(timed)
    }

  /** Callback wired by `NodeLoop` to re-arm or clear Node's `setTimeout`. */
  var rearm: () => Unit = () => ()

  protected def claimHeap(): Unit = ()
  protected def releaseHeap(): Unit = ()

  protected def earliestChanged(): Unit = rearm()

  /** Notifies `NodeLoop` when the heap empties so Node's timer can be cleared and won't keep the process alive. */
  override protected def emptied(): Unit = rearm()

  def isEmpty: Boolean = !hasTimers

  /** No-op: handles manage their own Node listeners via `WaitableHandle.waiterWaits`. */
  def startListening(handle: WaitableHandle, read: Boolean): Unit = ()

  /** Stops active readiness listening on `handle` after an idle readiness report. */
  override def stopListening(handle: WaitableHandle, read: Boolean): Unit = handle.stopListening(read)

  protected def makeSchedule(nanos: Long, body: Runnable): DoAfter =
    new DoAfter(Deadlines.deadlineAfter(System.nanoTime(), nanos), () => body.run())
}

/** One-shot cancellable callback scheduled on `NodeSource`'s timer heap. */
final class DoAfter(val deadlineNow: Long, body: () => Unit) extends shareable.TimerHeap.TimerOp, Cancellable {
  private var cancelled = false

  def claimAtDeadline(): Boolean = !cancelled

  def timerWakeup(now: Long): Unit = body()

  /** Marks this timer cancelled so `body` will not run; callers remove it from the heap separately. */
  def cancel(): Unit = cancelled = true
}
