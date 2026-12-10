package gears.async.io.eventpolling

import gears.async.Async
import gears.async.io.shareable.BackendOp
import gears.async.io.shareable.HandleOwner
import gears.async.io.shareable.PoolOpWorker
import gears.async.io.shareable.Starvation
import gears.async.io.shareable.WorkpoolScheduler
import gears.async.native.NativeSuspend

/** Workpool scheduler for Scala Native with `workers` workers, each owning an OS `EventPoller` (`EpollScheduler` or
  * `KqueueScheduler`). Stalled workers are reported to `onStarvation` (see `Starvation`).
  */
abstract class EventPollingScheduler(workers: Int, onStarvation: Starvation.Handler)
    extends WorkpoolScheduler[EventPollingOps.type](EventPollingBackend, EventPollingOps, workers, onStarvation),
      NativeSuspend {
  override protected def selectWorker() = workerOfCurrentThread()

  override def makeWorker(id: Int, owner: HandleOwner): EventPollingWorker

  /** Worker for the native event-polling backend, independent of the concrete `EventPoller`. */
  abstract class EventPollingWorker(id: Int, owner: HandleOwner)
      extends PoolOpWorker[EventPoller](id, owner),
        EventPoller {
    type Op = EventPollingOp

    /** Executes blocking work in place on this worker thread (handing off the worker) when idle, or off-thread
      * otherwise (see `WorkOffThread.performInPlace`).
      */
    protected[io] def performBlocking(work: BackendOp.OffThread[EventPoller])(using Async): Unit =
      work.performInPlace(this)
  }
}

object EventPollingScheduler {

  /** Creates the platform-specific `EventPollingScheduler` selected at link time (see
    * `EventPollingBackend.scheduler`).
    */
  def apply(workers: Int, onStarvation: Starvation.Handler = Starvation.printWarning): EventPollingScheduler =
    EventPollingBackend.scheduler(workers, onStarvation)
}
