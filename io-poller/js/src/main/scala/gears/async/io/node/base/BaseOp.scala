package gears.async.io.node.base

import gears.async.Async
import gears.async.GearsCancellationException
import gears.async.io.shareable
import gears.async.io.shareable.WorkpoolScheduler

import java.util.concurrent.TimeoutException
import scala.util.Failure

/** Base operation for the Node.js backend, reusing `AbstractTimerHeapOp` for entry/exit, claiming, settlement,
  * timeouts, and cancellation, with timers registered on `NodeSource`.
  */
trait BaseOp extends shareable.BackendOp[NodeSource.type] {
  final def _holdTimer(source: NodeSource.type): Unit = source.addTimer(this)

  /** Returns whether the last submission suspended its performer (yielding a turn to Node's event loop). */
  def suspendedPerformer: Boolean
}

/** Base state for callback-driven Node.js operations (the single-threaded counterpart to `WorkOffThread`).
  *
  * Until Node invokes its callback, an operation either waits unclaimed (so cancellation or timeout settles it
  * immediately) or is claimed via `claimForCall` for an uncancellable Node call (recording any intervening cancellation
  * or timeout in `interruptedBy` for the callback to handle).
  */
trait CallState extends shareable.AbstractTimerHeapOp, shareable.TimeoutOnWake, BaseOp {

  /** Whether this operation is currently claimed for an in-flight Node callback call. */
  private var calling = false

  override protected def reset(): Unit = {
    calling = false
    super.reset()
  }

  /** Returns `true` if this operation is still active and unsettled. */
  protected final def pending: Boolean = !settled

  /** Claims the operation on the performer's behalf for an uncancellable Node callback call. */
  protected final def claimForCall(): Unit = {
    if !claimAtWork() then throw new IllegalStateException(s"$this is not waiting")
    calling = true
    expose()
  }

  /** Settles this operation with `failure` (or success if `null`), either completing a `claimForCall` claim or claiming
    * an unclaimed waiting operation if not already settled.
    */
  protected final def complete(failure: Throwable | Null): Unit = {
    val outcome = if failure == null then WorkpoolScheduler.SuccessUnit else Failure(failure)
    if calling then {
      calling = false
      completeFromWork(outcome)
    } else if !settled && claimAtWork() then completeFromWork(outcome)
  }

  /** Releases a `claimForCall` claim and fails the operation with `failure` if starting the Node call threw. */
  protected final def abandonCall(failure: Throwable): Unit =
    if calling then {
      calling = false
      completeFromWork(Failure(failure))
    }

  /** Returns the cancellation or timeout exception that arrived while an uncancellable call was in flight, or `null`
    * if none arrived.
    */
  protected final def interruptedBy: Throwable | Null =
    if cancelledDuringWork then new GearsCancellationException()
    else {
      val limit = minDeadline
      if hasDeadline && System.nanoTime() - limit >= 0 then new TimeoutException(s"$this timed out") else null
    }

  override def toString: String = getClass.getSimpleName
}

/** Single-use Node callback operation (rejects concurrent or repeated performances). */
abstract class SingleUseOp extends shareable.SingleUseAbstractTimerHeapOp, CallState

/** Repeatable Node callback operation (one concurrent performer at a time). */
abstract class RepeatableOp extends shareable.RepeatableAbstractTimerHeapOp, CallState

/** Mixin for operations whose work is an asynchronous Node callback call, mixed into `SingleUseOp` or
  * `RepeatableOp`.
  */
trait CallOp extends CallState {

  /** Starts the asynchronous Node call; any thrown exception fails the operation. */
  protected def call(): Unit

  /** Cleanup hook run when the submission finishes (whether succeeded, failed, timed out, or cancelled). */
  protected def finish(): Unit = ()

  /** The performing run's `HandleOwner`, captured on entry so callbacks can assign it to newly opened handles. */
  protected final def runOwner: shareable.HandleOwner = performedFor.nn

  private var performedFor: shareable.HandleOwner | Null = null

  /** Validation hook called on entry before `call()` (e.g., to verify handle ownership). */
  protected def admit(owner: shareable.HandleOwner): Unit = ()

  /** Initiates `call()` and parks until settled (registering any timeout on `source`). If `call()` throws after
    * claiming the operation, calls `abandonCall` so the claim is released cleanly.
    */
  final def performCall(source: NodeSource.type)(using Async): Unit =
    try {
      val owner = source.handleOwner
      performedFor = owner
      admit(owner)
      try call()
      catch {
        case failure: Throwable =>
          abandonCall(failure)
          throw failure
      }
      if !settled then {
        expose()
        if hasDeadline then holdTimerOn(source)
      }
      parkUntilSettled()
    } finally finish()

  /** Dispatches execution of this callback-based Node operation via `performCall`. */
  final def performOn(performer: shareable.OpPerformer[NodeSource.type] & NodeSource.type)(using Async): Unit =
    performCall(performer)
}

/** Mixin for uncancellable callback calls on an existing handle (e.g., file I/O or datagram send). Holds both a handle
  * work claim (so close waits for the callback) and an operation claim (so cancellation/timeout is deferred until the
  * callback runs).
  */
trait HandleCall[H <: BaseHandle] extends CallOp {
  protected def handle: H

  /** Verifies that `handle` belongs to `owner`. */
  override protected def admit(owner: shareable.HandleOwner): Unit = owner.check(handle)

  /** Claims work on `handle` and claims this operation before running `body`; rolls back both claims if `body`
    * throws.
    */
  protected final def calling(body: => Unit): Unit = {
    handle.claimWork()
    try {
      claimForCall()
      body
    } catch {
      case failure: Throwable =>
        handle.releaseWork()
        throw failure
    }
  }

  /** Called when Node invokes the callback: releases the handle work claim and returns any intervening cancellation,
    * timeout, or handle-close exception (or `null` if the operation's outcome should stand).
    */
  protected final def returned(): Throwable | Null = {
    handle.releaseWork()
    val came = interruptedBy
    if came != null then came else handle.failureIfClosed
  }
}

/** Base class for readiness-driven Node operations (extending `shareable.AbstractReadinessOp`): tries work immediately
  * and waits on `handle` until Node delivers readiness if blocked.
  */
abstract class AbstractReadinessOp[H <: WaitableHandle](protected val handle: H)
    extends shareable.AbstractReadinessOp[H](handle),
      BaseOp,
      shareable.BackendOp.Readiness[NodeSource.type]
