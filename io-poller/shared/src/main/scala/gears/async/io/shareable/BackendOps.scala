package gears.async.io.shareable

import gears.async.Async

/** An operation for a backend whose event sources have type `S` (either pool workers or a single-threaded event loop).
  * Each operation extends one of the sub-traits below, which dispatches execution via `performOn` so performers do not
  * need runtime type checks.
  */
trait BackendOp[S <: EventSource] extends TimerHeapOp {
  type Source = S

  /** Performs this operation on `performer`, an event source belonging to its backend. When this returns, the operation
    * is complete; any exception thrown is its failure.
    */
  def performOn(performer: OpPerformer[S] & S)(using Async): Unit
}

/** Operation categories supported by shared backends. Each backend operation mixes in one of these traits alongside the
  * shared implementation class that performs its work; backends with platform-specific execution models may define
  * additional categories alongside these.
  */
object BackendOp {

  /** An operation that waits for its handle to become ready on the listening event source (see `ReadyWaiting`). */
  trait Readiness[S <: EventSource] extends BackendOp[S] {
    def performWhenReady(self: S)(using Async): Unit
    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = performWhenReady(performer)
  }

  /** An operation that completes immediately without waiting (see `ImmediateOp`). */
  trait Immediate[S <: EventSource] extends BackendOp[S] {
    def perform(owner: HandleOwner): Unit
    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = perform(performer.handleOwner)
  }

  /** An operation whose work blocks (see `WorkOffThread`). Depending on the backend (`OpPerformer.performBlocking`), it
    * runs on a blocking-pool thread, on the caller's thread, or in place on a worker thread after handing off the
    * worker.
    */
  trait OffThread[S <: EventSource] extends BackendOp[S] {
    def performOffThread(worker: Worker & S)(using Async): Unit
    def performOnCaller(worker: Worker & S)(using Async): Unit
    def performInPlace(worker: Worker & S)(using Async): Unit
    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = performer.performBlocking(this)
  }

  /** A connect operation, which creates a handle and then waits for the connection to complete (see
    * `AbstractConnectOp`).
    */
  trait Connect[S <: EventSource] extends BackendOp[S] {
    def performConnect(self: S)(using Async): Unit
    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = performConnect(performer)
  }

  /** A timer or deadline operation whose only work is waiting on a timer heap (`OpPerformer.performTimed`). */
  trait Timed[S <: EventSource] extends BackendOp[S] {
    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = performer.performTimed(this)
  }

  /** A close operation, which waits for in-flight work and readiness listeners on the handle to finish (see
    * `AbstractCloseOp`).
    */
  trait Close[S <: EventSource] extends BackendOp[S] {
    def performClose(self: S)(using Async): Unit
    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = performClose(performer)
  }
}

/** An event source (a pool worker or a platform's single event loop) that executes backend operations according to
  * their category. Subclasses define how blocking operations run (`performBlocking`) and may override how timed
  * operations are handled.
  */
trait OpPerformer[S <: EventSource] { self: S =>

  /** Runs a blocking operation according to this backend's strategy. */
  protected[io] def performBlocking(work: BackendOp.OffThread[S])(using Async): Unit

  /** Waits for a timer or a deadline on this source's heap. */
  protected[io] def performTimed(timed: BackendOp.Timed[S])(using Async): Unit = {
    timed.holdTimerOn(this)
    timed.parkUntilSettled()
  }
}
