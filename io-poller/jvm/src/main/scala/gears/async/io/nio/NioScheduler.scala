package gears.async.io.nio

import gears.async.Async
import gears.async.Cancellable
import gears.async.GearsCancellationException
import gears.async.io.Backend
import gears.async.io.shareable.BackendOp
import gears.async.io.shareable.HandleOwner
import gears.async.io.shareable.PoolOpWorker
import gears.async.io.shareable.Starvation
import gears.async.io.shareable.WorkpoolScheduler

import java.util.concurrent.ThreadFactory
import scala.concurrent.duration.FiniteDuration

/** Workpool scheduler for JVM NIO backends: runs `workers` selector-based workers, each with a `Selector`, timer heap,
  * and task inbox, serving futures implemented as virtual threads. Operations are attempted on the future's thread;
  * waiting operations register their timeout and channel on a worker, which performs the work on readiness and wakes
  * the future.
  *
  * Subclasses supply the virtual-thread `ThreadFactory` via `threads`.
  */
abstract class NioScheduler(
    backend: Backend { type Interface = NioOps.type },
    workers: Int,
    onStarvation: Starvation.Handler
) extends WorkpoolScheduler[NioOps.type](backend, NioOps, workers, onStarvation),
      VirtualThreadSuspend {

  /** Factory creating virtual threads for futures. */
  protected def threads: ThreadFactory

  protected final def startThread(body: Runnable): Unit = threads.newThread(body).start()

  /** Starts `body` on a new virtual thread, rejecting submissions after shutdown (`IllegalStateException`, translating
    * internal `RejectedExecutionException` when workers carry virtual threads).
    */
  override def execute(body: Runnable): Unit =
    try startThread(body)
    catch
      case refused: java.util.concurrent.RejectedExecutionException =>
        throw new IllegalStateException(refused.getMessage, refused)

  override private[async] def scheduleBoundary(body: Label[Unit] ?=> Unit)(using s: Scheduler): Unit =
    startBoundary(body)

  /** Unparks the suspended virtual thread without running it inline on the caller's thread. */
  override private[async] def resumeAsync[T, R](suspension: Suspension[T, R])(arg: T)(using s: Scheduler): Unit =
    wake(suspension, arg)

  /** Schedules `body` on a worker timer heap, launching it on its own virtual thread when due so it does not run on the
    * worker thread.
    */
  override def schedule(delay: FiniteDuration, body: Runnable): Cancellable =
    super.schedule(delay, () => execute(body))

  /** Yields the caller's virtual thread. Throws a cancellation if the caller has been cancelled, before the yield or
    * during it, so a computation that yields as it goes can be cancelled.
    */
  override def `yield`()(using async: Async): Unit = {
    if async.group.isCancelled then throw new GearsCancellationException()
    Thread.`yield`()
    if async.group.isCancelled then throw new GearsCancellationException()
  }

  override def makeWorker(id: Int, owner: HandleOwner): NioWorker = new NioWorker(id, owner)

  /** Whether futures run on independent threads (not mounted directly on pool workers), allowing blocking operations to
    * run directly on the caller's virtual thread and already-due timers to yield.
    */
  protected def futuresOnOwnThreads: Boolean = false

  class NioWorker(id: Int, owner: HandleOwner) extends PoolOpWorker[NioPoller](id, owner), NioPoller {
    type Op = NioOp

    // On a thread of its own a timer already due gives the other threads their turn, and is done.
    override protected[io] def performTimed(timed: BackendOp.Timed[NioPoller])(using Async): Unit = timed match
      case timer: NioMakeTimer if futuresOnOwnThreads && timer.isDue => Thread.`yield`()
      case _                                                         => super.performTimed(timed)

    protected[io] def performBlocking(work: BackendOp.OffThread[NioPoller])(using Async): Unit =
      if futuresOnOwnThreads then work.performOnCaller(this) else work.performOffThread(this)
  }
}

/** Scheduler for `NioBackend`: futures run on the JDK's virtual-thread scheduler while pool workers handle selectors
  * and timers. Each virtual thread hashes to a consistent worker so its operations stay localized to one worker.
  */
final class NioThreadsScheduler(workers: Int, onStarvation: Starvation.Handler = Starvation.printWarning)
    extends NioScheduler(NioBackend, workers, onStarvation) {

  protected val threads: ThreadFactory = Thread.ofVirtual().name("gears-io-", 0L).factory()

  override protected def selectWorker(): PoolWorker = workerFor(Thread.currentThread().threadId())

  override protected def futuresOnOwnThreads: Boolean = true

  /** Disabled because futures run on the JDK scheduler and non-suspending ops cannot starve pool workers. */
  override protected def budgetSpent(worker: PoolWorker): Boolean = false
}

/** Scheduler for `NioPoolBackend`: mounts virtual threads directly onto pool workers via `VirtualCarriers` so woken
  * futures continue on the waking worker's thread without a thread handoff. Waiting operations prefer the carrying
  * worker.
  *
  * Virtual threads may still migrate between workers (e.g., if parked on a monitor or woken by a JDK thread), so no
  * operation relies on worker-thread affinity for correctness—selecting the carrying worker is purely an optimization.
  */
final class NioPoolScheduler(workers: Int, onStarvation: Starvation.Handler = Starvation.printWarning)
    extends NioScheduler(NioPoolBackend, workers, onStarvation) {

  /** Submits virtual-thread continuations to the carrying worker (preserving locality) or round-robin across workers.
    */
  protected val threads: ThreadFactory = VirtualCarriers.factory { continuation =>
    try runOnWorker(continuation)
    catch
      case shutDown: IllegalStateException =>
        throw new java.util.concurrent.RejectedExecutionException(shutDown.getMessage)
  }

  override protected def callerThread(): Thread = VirtualCarriers.currentCarrier()

  override protected def selectWorker(): PoolWorker = {
    val carrying = workerOf(callerThread())
    if carrying != null then carrying else workerFor(Thread.currentThread().threadId())
  }
}
