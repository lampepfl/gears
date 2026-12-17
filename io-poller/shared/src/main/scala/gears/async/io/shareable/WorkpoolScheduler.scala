package gears.async.io.shareable

import gears.async.Async
import gears.async.AsyncOperations
import gears.async.AsyncSupport
import gears.async.Cancellable
import gears.async.CompletionGroup
import gears.async.Scheduler
import gears.async.io.Backend
import gears.async.io.Interface
import gears.async.io.Io
import gears.async.io.shareable.TimerHeap
import gears.async.io.shareable.TimerHeap.TimerOp

import scala.concurrent.duration.FiniteDuration
import scala.util.Success
import scala.util.Try

import WorkpoolScheduler.{AsyncOp, ReentrantOp}

/** Base `Scheduler` and `Io` implementation managing a fixed pool of `workers` event-loop `Worker`s driven by pooled
  * `WorkerThread`s. Coordinates task submission, work-stealing, timer scheduling, handle ownership and shutdown, spare
  * driver threads for workers that step out to block, fatal-error propagation, and optional starvation monitoring
  * (`onStarvation`).
  *
  * Subclasses supply `makeWorker`, `selectWorker`, and suspension support.
  */
abstract class WorkpoolScheduler[I <: Interface { type Op <: AsyncOp & ReentrantOp }](
    val backend: Backend { type Interface <: I },
    val ops: I,
    workers: Int,
    onStarvation: Starvation.Handler = Starvation.printWarning
) extends Scheduler
    with AsyncSupport
    with AsyncOperations
    with Io[I] {

  override private[async] def resumeAsync[T, R](suspension: Suspension[T, R])(arg: T)(using s: Scheduler): Unit =
    // Not here and now: the caller holds the listener's lock, and may hold a source's, partway through changing it.
    val worker = workerOf(Thread.currentThread())
    if worker != null then worker.resumeNext(suspension, arg)
    // A pool that has shut down refuses it: like a timer still pending, that waiter is never resumed.
    else nextWorker().submit(() => suspension.resume(arg)): Unit

  /** Worker type belonging to this pool and performing its operations. */
  type PoolWorker = Worker { type Op = WorkpoolScheduler.this.Op }

  /** Creates worker `id` for this pool, with handles owned by `owner`. */
  def makeWorker(id: Int, owner: HandleOwner): PoolWorker

  /** Shared `HandleOwner` for this pool's run, passed to all workers and closed on shutdown. */
  private val handleOwner = new HandleOwner

  private val workerTicker = new java.util.concurrent.atomic.AtomicInteger(0)
  private val workerGroup: Array[PoolWorker] = Array.tabulate(workers)(makeWorker(_, handleOwner))

  /** The platform thread running the caller, which may differ from `Thread.currentThread()` when virtual threads run on
    * pool workers.
    */
  protected def callerThread(): Thread = Thread.currentThread()

  /** Returns the worker of this pool currently driven by `thread`, or `null` (stored directly on `WorkerThread`,
    * avoiding a map lookup).
    */
  protected final def workerOf(thread: Thread): PoolWorker | Null = thread match
    case thread: WorkpoolScheduler.WorkerThread =>
      val worker = thread.worker // null for a thread that has stepped out of its worker, or waits to be given one
      if worker != null && worker.id < workerGroup.length && (workerGroup(worker.id) eq worker) then
        worker.asInstanceOf[PoolWorker]
      else null // another pool's
    case _ => null

  /** Root `CompletionGroup` for the program (see `Backend.run`). Cancelled if any worker encounters a fatal error;
    * workers continue running so the program can unwind cleanly.
    */
  val rootGroup: CompletionGroup = CompletionGroup()

  private val firstFatal = new java.util.concurrent.atomic.AtomicReference[Throwable | Null](null)

  /** First fatal error encountered by any worker, or `null`. Rethrown by the runner once the program exits. */
  final def fatalFailure: Throwable | Null = firstFatal.get()

  private def failFatally(failure: Throwable): Unit = {
    firstFatal.compareAndSet(null, failure): Unit
    rootGroup.cancel()
  }

  /** LIFO pool of spare threads that previously stepped out of a worker to block (`Worker.stepOut`) and are retained
    * briefly to drive another worker (most recently used first for cache warmth). Guarded by its own monitor.
    */
  private val spares = new java.util.ArrayDeque[WorkpoolScheduler.WorkerThread]()

  /** Assigns a driver thread to `worker`, reusing a spare thread if available or starting a new one. */
  private def drive(worker: PoolWorker): Unit = {
    val spare = spares.synchronized(spares.pollLast())
    val thread = if spare != null then spare else new WorkpoolScheduler.WorkerThread(waitAsSpare)
    thread.setName(s"WorkpoolSchedulerWorker-${worker.id}")
    worker.driver = thread
    thread.worker = worker
    if spare != null then java.util.concurrent.locks.LockSupport.unpark(spare)
    else
      thread.setDaemon(true)
      thread.start()
  }

  /** Parks an unassigned spare thread until it receives a worker. Returns `true` if assigned, or `false` if idle for
    * `WorkpoolScheduler.SpareMillis` or if the pool has shut down (in which case the thread exits).
    */
  private def waitAsSpare(thread: WorkpoolScheduler.WorkerThread): Boolean = {
    thread.setName("WorkpoolSchedulerSpare")
    spares.synchronized(spares.addLast(thread))
    val deadline = System.nanoTime() + WorkpoolScheduler.SpareMillis * 1_000_000L
    while thread.worker == null do
      val left = deadline - System.nanoTime()
      if isShutDown || left <= 0 then
        // Taken off the list, it can be given no worker; if it was not there, one is being given it now.
        if spares.synchronized(spares.remove(thread)) then return false
        java.util.concurrent.locks.LockSupport.parkNanos(this, 1_000_000L)
      else java.util.concurrent.locks.LockSupport.parkNanos(this, left)
    true
  }

  workerGroup.foreach { worker =>
    worker.onFatal = failFatally
    worker.steal = () => stealFor(worker)
    worker.callThief = () => wakeThief(worker)
    worker.thiefWaits = () => anyParked(worker)
    worker.handOver = () => drive(worker)
  }
  // Only now: a worker's thread started as the worker was made would run it before its subclass had its fields.
  workerGroup.foreach(drive)

  /** Dedicated monitor thread polling workers every `Starvation.thresholdNanos / 2`. Any worker that has queued inbox
    * tasks or a due timer for at least `Starvation.thresholdNanos` without starting a new turn is considered starved
    * (see `Starvation`): its inbox tasks are migrated to a healthy worker on each check while the stall continues
    * (timers and handle events cannot be migrated), and `onStarvation` is invoked once per stall. Runs on its own
    * thread in case all workers are blocked; `null` if starvation monitoring is disabled.
    */
  private val starvationMonitor: Thread | Null =
    if Starvation.thresholdNanos <= 0 then null
    else {
      val thread = new Thread(() => watchForStarvation())
      thread.setName("WorkpoolSchedulerStarvationMonitor")
      thread.setDaemon(true)
      thread
    }

  private def watchForStarvation(): Unit = {
    val count = workerGroup.length
    val seenTurn = Array.fill(count)(-1L)
    val seenSince = new Array[Long](count)
    val reported = new Array[Boolean](count)
    // Whether each worker, at this look, has something waiting and is on the turn it was on at the last.
    val stuck = new Array[Boolean](count)
    val threshold = Starvation.thresholdNanos
    try
      while !isShutDown do
        Thread.sleep(Math.max(1L, threshold / 2_000_000L))
        val now = System.nanoTime()
        var i = 0
        while i < count do
          val worker = workerGroup(i)
          val turn = worker.turnsBegun
          val waiting = worker.hasWaiting(now)
          if turn != seenTurn(i) then
            seenTurn(i) = turn
            seenSince(i) = now
            reported(i) = false
            stuck(i) = false
          else
            // A long turn with nothing waiting is not starvation; start the clock on the first poll that observes
            // waiting work (`!stuck(i)`), not from the previous poll. Otherwise, if the monitor thread is delayed
            // past `threshold` (e.g. on a busy machine), a task that just arrived would be reported as starved.
            if !reported(i) && (!waiting || !stuck(i)) then seenSince(i) = now
            stuck(i) = waiting
          i += 1
        i = 0
        while i < count do
          if stuck(i) && (reported(i) || now - seenSince(i) >= threshold) then
            val worker = workerGroup(i)
            val moved = relieve(worker, stuck, reported)
            if !reported(i) then
              reported(i) = true // once for each time it is kept
              // A handler that throws must not end the monitor.
              try onStarvation(new Starvation.Report(worker.driver.nn, now - seenSince(i), moved))
              catch case _: Throwable => ()
          i += 1
    catch case _: InterruptedException => () // shut down
  }

  /** Migrates queued inbox tasks from `starved` to the next healthy worker (neither `stuck` nor still on a previously
    * `reported` stalled turn). Returns the number of tasks moved, or `0` if no healthy worker is available.
    */
  private def relieve(starved: PoolWorker, stuck: Array[Boolean], reported: Array[Boolean]): Int = {
    val count = workerGroup.length
    var moved = 0
    var i = 1
    while i < count do
      val other = workerGroup((starved.id + i) % count)
      if !stuck(other.id) && !reported(other.id) then
        moved = if starved.hasQueued then starved.moveQueuedTo(other) else 0
        i = count
      else i += 1
    moved
  }
  if starvationMonitor != null then starvationMonitor.start()

  /** Selects the next worker in round-robin order for work submitted from outside the pool. */
  protected final def nextWorker(): PoolWorker = {
    val index = Math.floorMod(workerTicker.getAndIncrement(), workerGroup.length)
    workerGroup(index)
  }

  /** Deterministically maps `key` to a worker (spreading keys across the pool) for callers not running on a worker
    * thread.
    */
  protected final def workerFor(key: Long): PoolWorker = workerGroup(
    Math.floorMod(key, workerGroup.length.toLong).toInt
  )

  protected final def workerOfCurrentThread(): PoolWorker =
    val worker = workerOf(callerThread())
    if worker == null then throw new IllegalStateException("Current thread is not a worker")
    worker

  /** Selects the worker that performs an operation and holds its timeout deadline. When the caller runs on a worker
    * thread, selecting that worker ensures timers cannot fire concurrently while the operation runs on it.
    */
  protected def selectWorker(): PoolWorker

  type Scheduler = this.type

  /** Performs `op` on `selectWorker()` with `timeoutMillis`, yielding first if the worker's non-suspending op budget is
    * spent so continuously ready operations cannot starve other tasks, timers, or I/O events.
    */
  override def performWithin(op: Op, timeoutMillis: Long)(using Async): Unit = {
    op.performWith {
      var worker = selectWorker()
      // An op that completes immediately never yields its worker: a future whose ops are always ready (e.g. reading
      // at EOF) would monopolize the worker and starve other tasks, timers, and handle events.
      if budgetSpent(worker) then
        `yield`()
        worker = selectWorker() // the future may go on elsewhere
      op.setTimeout(timeoutMillis)
      try {
        worker.performOp(op)
      } finally {
        op.clearTimeout()
      }
    }
  }

  /** Returns whether the caller should yield before performing an operation on `worker` (see `Worker.opBudgetSpent`).
    * Intended for pools whose futures run directly on worker threads.
    */
  protected def budgetSpent(worker: PoolWorker): Boolean = worker.opBudgetSpent()

  /** Set once shutdown begins so `execute` and `schedule` reject new work that would never run. */
  @volatile private var isShutDown = false

  private def checkRunning(): Unit =
    if isShutDown then throw new IllegalStateException("Scheduler has shut down")

  /** Stops all workers, waits for them to finish in-flight work, and closes any remaining open handles. Pending timers
    * do not fire. Must be called from outside the pool after the program completes (a worker cannot wait on itself).
    */
  final def shutdown(): Unit = {
    if workerOf(Thread.currentThread()) != null then
      throw new IllegalStateException("Can't shut down a scheduler from one of its workers")
    // While the workers are still there to drop them.
    handleOwner.closeAll()
    isShutDown = true
    workerGroup.foreach(_.stop())
    if starvationMonitor != null then starvationMonitor.interrupt()
    workerGroup.foreach(_.driver.nn.join())
    // The spare threads leave as they find the pool shut down.
    spares.synchronized(spares.toArray(new Array[WorkpoolScheduler.WorkerThread](0))).foreach { spare =>
      java.util.concurrent.locks.LockSupport.unpark(spare)
    }
  }

  /** Submits `body` to the current worker's inbox when called from a pool worker (preserving locality for related
    * futures and handles, while remaining stealable via `stealFor`), or round-robin across workers from external
    * threads.
    */
  override def execute(body: Runnable): Unit = runOnWorker(body)

  /** Submits `body` to a pool worker (local worker if on one, otherwise round-robin). */
  protected final def runOnWorker(body: Runnable): Unit =
    checkRunning()
    val current = workerOf(callerThread())
    if current != null then current.spawnLocal(body)
    // The check alone can pass just before the workers leave.
    else if !nextWorker().submit(body) then throw new IllegalStateException("Scheduler has shut down")

  /** Steals half of the surplus tasks from the worker with the largest backlog into `thief`'s inbox, returning one task
    * for `thief` to run immediately or `null` if no worker has surplus tasks.
    */
  private def stealFor(thief: PoolWorker): Runnable | Null = {
    val count = workerGroup.length
    var task: Runnable | Null = null
    var looks = count // each look that finds nothing to take was beaten to it by another thief
    while task == null && looks > 0 do
      var most = 0
      var from: PoolWorker | Null = null
      var i = 1
      while i < count do
        val worker = workerGroup((thief.id + i) % count)
        val spare = worker.spare
        if spare > most then
          most = spare
          from = worker
        i += 1
      if from == null then looks = 0
      else
        task = from.takeHalfFor(thief)
        looks -= 1
    task
  }

  private def anyParked(busy: PoolWorker): Boolean = {
    val count = workerGroup.length
    var i = 1
    while i < count do
      if workerGroup((busy.id + i) % count).isParked then return true
      i += 1
    false
  }

  /** Wakes one parked idle worker (other than `busy`), if any, so it can steal work from `busy`. */
  private def wakeThief(busy: PoolWorker): Unit = {
    val count = workerGroup.length
    var i = 1
    while i < count do
      val worker = workerGroup((busy.id + i) % count)
      if worker.wakeIfParked() then i = count
      else i += 1
  }

  override def schedule(delay: FiniteDuration, body: Runnable): Cancellable = {
    checkRunning()
    nextWorker().runAfter(delay.toNanos, body)
  }

}

object WorkpoolScheduler {

  /** Operation scheduled by `WorkpoolScheduler`: supports per-submission timeouts (`setTimeout`/`clearTimeout`) and
    * suspending the performer until settled (`parkUntilSettled`).
    */
  trait AsyncOp extends TimerOp {
    def setTimeout(timeoutMillis: Long): Unit

    /** Suspends until the operation is settled and returns or throws its outcome. If the performer is cancelled while
      * waiting, the operation is settled as cancelled immediately if unclaimed; otherwise the performer waits for the
      * claim holder to finish (which checks for cancellation or delivers its completed outcome). The operation itself
      * is never linked to a cancellation group.
      */
    def parkUntilSettled()(using Async): Unit

    def clearTimeout(): Unit
  }

  val SuccessUnit: Try[Unit] = Success(())

  /** Maximum consecutive non-suspending operations a worker performs before the next operation yields. */
  inline val OpBudget = 64

  /** Idle timeout in milliseconds before an unassigned spare worker thread exits. */
  inline val SpareMillis = 60_000L

  /** Thread that drives a `Worker` and stores a direct reference to it for fast lookup. `worker` becomes `null` after
    * stepping out to block (`Worker.stepOut`) until reassigned; when unassigned it waits via `spare` and exits if
    * `spare` returns `false`.
    */
  final class WorkerThread(spare: WorkerThread => Boolean) extends Thread {
    @volatile private[shareable] var worker: Worker | Null = null

    override def run(): Unit = {
      var alive = true
      while alive do
        val driven = worker
        if driven == null then alive = spare(this)
        else
          driven.loop()
          // Still its worker: the worker has stopped for good, and so does the thread. Otherwise the thread stepped
          // out of it, and goes on to wait for another.
          if worker eq driven then alive = false
    }
  }

  trait ReentrantOp {

    /** Runs `fn` bracketed by `requestEntry()` and `requestExit()`. The operation is not linked to any cancellation
      * group; cancellation is observed during `parkUntilSettled`.
      */
    inline final def performWith(inline fn: Async ?=> Unit)(using Async): Unit =
      requestEntry()
      try fn
      finally requestExit()

    /** Acquires an entry permit. */
    def requestEntry()(using Async): Unit

    /** Releases or resets the entry permit on exit. */
    def requestExit()(using Async): Unit
  }
}
