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

    /** Attempts this operation on its handle, parking until readiness is reported by `self` (or the handle's existing
      * listener) if the handle is not immediately ready.
      */
    def performWhenReady(self: S)(using Async): Unit

    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = performWhenReady(performer)
  }

  /** An operation that completes immediately without waiting (see `ImmediateOp`). */
  trait Immediate[S <: EventSource] extends BackendOp[S] {

    /** Executes this operation synchronously, using `owner` to register new handles or validate existing ones. */
    def perform(owner: HandleOwner): Unit

    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = perform(performer.handleOwner)
  }

  /** An operation whose work blocks (see `WorkOffThread`). Depending on the backend (`OpPerformer.performBlocking`), it
    * runs on a blocking-pool thread, on the caller's thread, or in place on a worker thread after handing off the
    * worker.
    */
  trait OffThread[S <: EventSource] extends BackendOp[S] {

    /** Submits the blocking work to a background thread pool and parks until completion, using `worker` to track any
      * deadline and receive completion.
      */
    def performOffThread(worker: Worker & S)(using Async): Unit

    /** Runs the blocking work directly on the caller's thread (when the thread may safely block), falling back to
      * [[performOffThread]] if the operation does not wait for work to return; `worker` schedules any deadline.
      */
    def performOnCaller(worker: Worker & S)(using Async): Unit

    /** Steps the current thread out of `worker` to run the blocking work in place and rejoins afterward, falling back
      * to [[performOffThread]] if `worker` has other queued tasks or cannot hand off to a replacement thread.
      */
    def performInPlace(worker: Worker & S)(using Async): Unit

    final def performOn(performer: OpPerformer[S] & S)(using Async): Unit = performer.performBlocking(this)
  }

  /** A connect operation, which creates a handle and then waits for the connection to complete (see
    * `AbstractConnectOp`).
    */
  trait Connect[S <: EventSource] extends BackendOp[S] {

    /** Initiates the connection, registers the new handle with `self.handleOwner`, and waits for write readiness on
      * `self` until the connection completes (closing the handle on failure or cancellation).
      */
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

    /** Requests closure of the handle and returns immediately if idle, or parks until in-flight work finishes (tracking
      * any configured deadline on `self`).
      */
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
