package gears.async.io.shareable

import gears.async.Async
import gears.async.CompletionGroup
import gears.async.GearsCancellationException
import gears.async.Listener
import gears.async.io.Repeatable
import gears.async.io.shareable.TimerHeapOp.CancelledSentinel
import gears.async.io.shareable.TimerHeapOp.Outcome

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.TimeoutException
import scala.util.Failure
import scala.util.Try
import scala.util.control.NonFatal

object TimerHeapOp {
  trait Hooks {
    def onEntry(): Unit = ()
  }

  /** Claim marker and `Outcome` sentinel indicating cancellation (thrown as `GearsCancellationException`). */
  case object CancelledSentinel

  /** Claim marker acquired when a timer heap fires this operation's deadline or timeout (`claimAtDeadline`). */
  case object TimerFired

  /** Claim marker acquired when an asynchronous handle close completes (`claimAtCloseFire`). */
  case object CloseFired

  /** Claim marker acquired on handle readiness or close wakeup (`claimAtReady`). */
  case object ReadyFired

  /** Claim marker acquired when off-thread work completes (`claimAtWork`). */
  case object WorkFired

  /** Settled result of an operation: a `Try[Unit]` completion or `CancelledSentinel`. */
  type Outcome = Try[Unit] | CancelledSentinel.type
}

/** An async, reentrant `WorkpoolScheduler` operation whose deadline or timeout can be held on a backend `TimerSource`
  * (`Source`) via `holdTimerOn` and later removed by `clearTimeout`.
  */
trait TimerHeapOp extends WorkpoolScheduler.AsyncOp, WorkpoolScheduler.ReentrantOp {

  /** Timer source type that can hold this operation's deadline or timeout (its backend's workers). */
  type Source <: TimerHeap.TimerSource

  /** Registers this operation directly on `source`'s timer heap. Implemented by each backend; callers should use
    * `holdTimerOn`.
    */
  protected def holdTimer(source: Source): Unit

  /** Registers this timed operation on `source`'s timer heap so `clearTimeout` can later remove it; the sole entry
    * point for adding an operation to a timer heap.
    */
  def holdTimerOn(source: Source): Unit
}

abstract class AbstractTimerHeapOp private[shareable] ()
    extends Async.Source[Outcome]
    with TimerHeapOp
    with TimerHeapOp.Hooks {

  /** Perform work after a timer has woken and there was no timeout. Result will be used to complete the operation.
    */
  def wakeup(resumedAt: Long): Outcome

  /** Waits for this operation's outcome and returns or throws it. The wait runs in the performer's cancellation group,
    * so cancellation interrupts the wait and is handled on the performer's thread: if nothing has claimed the
    * operation, it is settled as cancelled; otherwise, the performer waits uncancellably for the claim holder to finish
    * and returns that outcome (the group remains cancelled). Because the operation is not linked directly to the group,
    * no other thread cancels it.
    */
  def parkUntilSettled()(using async: Async): Unit = {
    exposed = true
    val out =
      outcomeOf(result.get()) match
        case null =>
          waited = true
          try Parking.parkOn(this)
          catch
            case _: CancellationException =>
              if cancelByPerformer() then TimerHeapOp.CancelledSentinel
              else Parking.parkUncancelled(this) // claimed: its outcome is the op's
        case outcome => outcome
    out match
      case result: Try[Unit]             => result.get
      case TimerHeapOp.CancelledSentinel => throw new GearsCancellationException()
  }

  // async state management

  /** Handles performer cancellation (as called by `parkUntilSettled`, the sole cancellation path): sets `_cancelLater`
    * for any current claim holder to observe before doing work, and settles the operation as cancelled if unclaimed.
    * Returns `true` if settled here.
    */
  private[io] final def cancelByPerformer(): Boolean =
    _cancelLater = true
    settleCancelled()

  /** Flag set when cancellation arrives while the operation is claimed, checked by the claim holder before working. */
  @volatile private var _cancelLater: Boolean = false

  /** Ownership marker for settling this submission: `null` while unclaimed, then set atomically to the claim marker
    * (timer, readiness, close, work, or cancel). Only the claim holder may settle the operation.
    */
  private val claim = AtomicReference[AnyRef | Null](null)

  /** Holds `null` initially, then the waiting performer's `Listener` while parked, and finally the `Outcome`. Settling
    * atomically swaps in the outcome and extracts any listener, so once the performer sees an outcome it can exit and
    * reuse the operation immediately without waiting on any lock.
    */
  private val result = AtomicReference[AnyRef | Null](null)

  private def outcomeOf(value: AnyRef | Null): Outcome | Null = value match
    case outcome: Try[?]               => outcome.asInstanceOf[Try[Unit]]
    case TimerHeapOp.CancelledSentinel => TimerHeapOp.CancelledSentinel
    case _                             => null

  def settled: Boolean = outcomeOf(result.get()) != null

  /** Resets per-submission state before the next performance of a repeatable operation, skipping atomic writes for
    * fields that remained untouched on fast-path completions.
    */
  protected def reset(): Unit = {
    exposed = false
    if waited then waited = false
    if _cancelLater then _cancelLater = false
    if claim.get() != null then claim.set(null)
    if result.get() != null then result.set(null)
  }

  /** Delivers `result` to the waiting performer's listener to resume it. */
  private def tell(waiting: Listener[Outcome], result: Outcome): Unit =
    waiting.completeNow(result, this): Unit

  /** Whether this submission may have been exposed to an external settler (timer heap, handle waiter, or close).
    * Accessed only by the performer thread.
    */
  private var exposed = false

  /** Whether this submission suspended its performer (false for fast-path completions). Accessed only by the performer
    * thread.
    */
  private var waited = false

  /** Returns whether the last submission suspended its performer (see `waited`), used by event loops to track
    * consecutive non-suspending operations.
    */
  final def suspendedPerformer: Boolean = waited

  /** Marks this submission as exposed to an external settler other than a timer heap (which `hasDeadline` tracks). */
  protected final def expose(): Unit = exposed = true

  /** Cleanup run when the performer exits. If exiting normally with an outcome, does nothing; if exiting abnormally
    * after exposing the operation to an external settler, claims the operation or waits for the current claim holder to
    * finish so a stale completion cannot race with a future submission.
    */
  protected final def leave()(using async: Async): Unit =
    if (exposed || hasDeadline) && outcomeOf(result.get()) == null then
      if !settleCancelled() then Parking.parkUncancelled(this): Unit

  /** Whether the performer requested cancellation while this operation was claimed. */
  protected def cancelledDuringWork: Boolean = {
    _cancelLater
  }

  protected inline def checkCancellationBeforeWork(inline body: Try[Unit]): Try[Unit] | CancelledSentinel.type = {
    if cancelledDuringWork then TimerHeapOp.CancelledSentinel
    else body
  }

  private def settleCancelled(): Boolean =
    if claim.compareAndSet(null, TimerHeapOp.CancelledSentinel) then
      settle(TimerHeapOp.CancelledSentinel)
      true
    else false

  /** Called by the claim holder to publish `outcome` and resume the performer if it is waiting. */
  private def settle(outcome: Outcome): Unit =
    result.getAndSet(outcome) match
      case waiting: Listener[?] => tell(waiting.asInstanceOf[Listener[Outcome]], outcome)
      case _                    => ()

  private def settleHolding(marker: AnyRef, outcome: Outcome): Unit =
    if claim.get() ne marker then throw new IllegalStateException("Did not claim work")
    settle(outcome)

  private def completeFromTimer(result: Outcome): Unit = settleHolding(TimerHeapOp.TimerFired, result)

  // gears.async.Source implementation

  final override def poll(k: Listener[Outcome]): Boolean =
    val outcome = outcomeOf(result.get())
    outcome != null && k.completeNow(outcome, this)

  final override def poll(): Option[Outcome] =
    val outcome = outcomeOf(result.get())
    if outcome == null then None else Some(outcome)

  /** Registers the single performer listener if no outcome is available yet, or completes it immediately otherwise. */
  final override def onComplete(k: Listener[Outcome]): Unit =
    if !result.compareAndSet(null, k) then
      val outcome = outcomeOf(result.get())
      if outcome == null then throw new IllegalStateException("Listener already registered")
      tell(k, outcome)

  /** Best-effort removal of listener `k` (a concurrent settler may already have taken it). */
  final override def dropListener(k: Listener[Outcome]): Unit = result.compareAndSet(k, null): Unit

  // end gears.async.Source implementation

  // TimerOp implementation

  // `worker` and `timeoutDeadline` are written only by the performer (one submission at a time) and read by whichever
  // worker's timer heap holds this op. `@volatile` suffices without an extra lock: each field is read independently,
  // and the timer heap reads the deadline while holding its own lock.

  /** The timer heap currently holding this operation, or `null`. */
  @volatile private var worker: TimerHeap.TimerSource | Null = null

  @volatile private var timeoutDeadline = -1L

  /** Intrinsic deadline of this operation (valid only when `hasOwnDeadline` is `true`). */
  protected def ownDeadline: Long = -1L

  /** Whether `ownDeadline` is valid (`ownDeadline` itself cannot use a negative sentinel since `System.nanoTime()`
    * values can be negative).
    */
  protected def hasOwnDeadline: Boolean = false

  final override def hasDeadline: Boolean = hasOwnDeadline || timeoutDeadline >= 0

  final def deadlineNow: Long =
    if !hasOwnDeadline then timeoutDeadline
    else
      val own = ownDeadline
      val limit = timeoutDeadline
      if limit >= 0 then math.min(limit, own) else own

  final def claimAtDeadline(): Boolean = {
    claim.compareAndSet(null, TimerHeapOp.TimerFired)
  }

  final def claimAtCloseFire(): Boolean = {
    claim.compareAndSet(null, TimerHeapOp.CloseFired)
  }

  protected def completeFromCloseFire(result: Outcome): Unit = settleHolding(TimerHeapOp.CloseFired, result)

  /** Atomically claims the operation for readiness wakeup or handle close (analogous to `claimAtDeadline`). */
  final def claimAtReady(): Boolean = {
    claim.compareAndSet(null, TimerHeapOp.ReadyFired)
  }

  protected def completeFromReady(result: Outcome): Unit = settleHolding(TimerHeapOp.ReadyFired, result)

  /** Atomically claims the operation for an off-thread work completion (see `WorkOffThread`). */
  protected final def claimAtWork(): Boolean = claim.compareAndSet(null, TimerHeapOp.WorkFired)

  protected final def completeFromWork(result: Outcome): Unit = settleHolding(TimerHeapOp.WorkFired, result)

  /** Releases a `claimAtReady` claim when the handle was not actually ready, allowing future claims. If cancellation
    * arrived while claimed (`_cancelLater`), attempts to re-claim and settle as cancelled (racing safely with the
    * performer's own re-claim). Returns `true` if the operation is still waiting.
    */
  final def releaseReady(): Boolean = {
    if claim.get() ne TimerHeapOp.ReadyFired then throw new IllegalStateException("Did not claim work")
    claim.set(null)
    if _cancelLater then settleCancelled(): Unit
    outcomeOf(result.get()) == null
  }

  /** Sets this submission's timeout deadline, or clears it if `t < 0` (no-op if already unset). Does not register on a
    * timer heap; use `holdTimerOn` for that.
    */
  final def setTimeout(t: Long): Unit =
    if t >= 0 || timeoutDeadline >= 0 then
      if t < 0 then timeoutDeadline = -1L
      else timeoutDeadline = TimerHeap.deadlineAfter(t * 1000000L)

  final def holdTimerOn(source: Source): Unit = {
    // Before it is there: `clearTimeout` must know where to take it from, whatever comes of putting it.
    worker = source
    holdTimer(source)
  }

  /** Removes this operation from its timer heap. Leaves `timeoutDeadline` intact until the next `setTimeout` so an
    * in-flight timer firing (which `parkUntilSettled` waits for) can still tell whether the timeout expired.
    */
  final def clearTimeout(): Unit =
    val w = worker
    if w != null then // else it was on no heap: see `holdTimerOn`
      worker = null
      w.removeTimer(this): Unit

  final def requestTimersUpdate(): Unit = {
    val w = worker
    if w != null then w.notifyDeadlineChange(this)
  }

  /** Called when the timer heap fires this operation's deadline (never called if already cancelled). Always runs while
    * holding the `TimerHeapOp.TimerFired` claim.
    */
  final def timerWakeup(resumedAt: Long): Unit =
    val timeoutDeadline0 = timeoutDeadline
    // The limit decides only if it has passed and came first: at a tie the op has made its own deadline.
    // A throwing `wakeup` becomes the outcome, so that the op is settled whatever happens.
    val result =
      try
        if timeoutDeadline0 >= 0 && resumedAt >= timeoutDeadline0 && (!hasOwnDeadline || timeoutDeadline0 < ownDeadline)
        then Failure(new TimeoutException("operation timed out"))
        else wakeup(resumedAt)
      catch
        case NonFatal(ex)     => Failure(ex)
        case fatal: Throwable =>
          // Not handled here, and thrown on: but an op left claimed would keep its performer waiting for ever, with
          // no cancel able to release it.
          completeFromTimer(Failure(fatal))
          throw fatal
    completeFromTimer(result)

  // end TimerOp implementation
}

abstract class SingleUseAbstractTimerHeapOp extends AbstractTimerHeapOp {
  private val spentState = AtomicInteger(0)
  final def requestEntry()(using Async): Unit = {
    if !spentState.compareAndSet(0, 1) then throw new IllegalStateException("Already consumed")
    try onEntry()
    catch
      case failure: Throwable =>
        // Not entered after all, so not linked either: `requestExit` will not be called to undo it.
        spentState.set(0)
        throw failure
  }
  final def requestExit()(using Async): Unit = {
    val entered = spentState.compareAndSet(1, 2) // Attempt to mark as exited
    if !entered then
      val v = spentState.get()
      if v == 0 then throw new IllegalStateException("Not entered")
      else throw new IllegalStateException("Already exited")
    leave()
  }
}

abstract class RepeatableAbstractTimerHeapOp extends AbstractTimerHeapOp with Repeatable {
  private val entered = AtomicBoolean(false)
  final def requestEntry()(using Async): Unit = {
    if !entered.compareAndSet(false, true) then throw new IllegalStateException("Concurrent entry not allowed")
    try {
      reset()
      onEntry()
    } catch {
      case failure: Throwable =>
        // Not entered after all, so not linked either: `requestExit` will not be called to undo it.
        entered.set(false)
        throw failure
    }
  }
  final def requestExit()(using Async): Unit = {
    if !entered.get() then throw new IllegalStateException("Not entered")
    try {
      leave()
    } finally {
      // Last: a performer let in any sooner would find this one still leaving.
      entered.lazySet(false)
    }
  }
}

/** Mixin for operations with no timer work of their own: implements `AbstractTimerHeapOp.wakeup` by failing with
  * `TimeoutException`, since the timer heap only wakes them on timeout.
  */
trait TimeoutOnWake extends TimerHeapOp {
  final def wakeup(resumedAt: Long): Outcome = Failure(new TimeoutException("Operation timed out"))
}
