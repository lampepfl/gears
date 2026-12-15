package gears.async.io
package shareable

import gears.async.Async
import gears.async.CompletionGroup
import gears.async.Future

import java.util.concurrent.atomic.AtomicInteger
import scala.util.Failure
import scala.util.Success
import scala.util.control.NonFatal

/** Unbounded cached thread pool for blocking operations (user blocking code, file I/O, DNS lookups) kept off worker
  * threads. Grows on demand and keeps idle threads alive for reuse.
  */
object BlockingPool {

  /** Idle timeout in milliseconds before an unused pool thread terminates. */
  inline val IdleMillis = 60_000L

  private val queue = new java.util.concurrent.LinkedBlockingQueue[Runnable]()

  /** Number of idle threads not yet claimed by a submitted task. `execute` claims an idle thread or spawns a new one so
    * every task has a thread available. Tasks are queued rather than handed off synchronously so callers never block
    * and threads can pick up queued tasks immediately without sleeping.
    */
  private val idle = AtomicInteger(0)
  private val count = AtomicInteger(0)

  def execute(task: Runnable): Unit = if claim() then queue.put(task) else start(task)

  private def claim(): Boolean = {
    var waiting = idle.get()
    while waiting > 0 do
      if idle.compareAndSet(waiting, waiting - 1) then return true
      else waiting = idle.get()
    false
  }

  private def start(first: Runnable): Unit = {
    val thread = new Thread(() => loop(first), s"gears-io-blocking-${count.incrementAndGet()}")
    thread.setDaemon(true)
    thread.start()
  }

  private def loop(first: Runnable): Unit = {
    var task: Runnable | Null = first
    while task != null do
      Thread.interrupted(): Unit // never begun with an interrupt meant for the last
      try task.run()
      catch case failure: Throwable => failure.printStackTrace() // the thread goes on
      task = next()
  }

  /** Waits up to `IdleMillis` for the next task. Returns `null` on timeout unless a task already claimed this thread
    * and is about to arrive.
    */
  private def next(): Runnable | Null = {
    idle.incrementAndGet()
    var claimed = false
    var task: Runnable | Null = null
    while task == null do
      try
        if claimed then task = queue.take()
        else
          task = queue.poll(IdleMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
          if task == null then
            if claim() then return null
            else claimed = true
      catch case _: InterruptedException => () // a late interrupt does not end the thread
    task
  }
}

/** Mixin for an operation whose work may block and therefore runs on a `BlockingPool` thread while the performer waits.
  * When `work` finishes, the pool thread attempts to claim the operation: if claimed, it exposes the result to the
  * caller via `commit` and completes the operation on the performer's worker; if the operation was already cancelled or
  * timed out, `commit` is skipped and `discard` cleans up any produced resource.
  *
  * Cancellation or timeout settles the operation immediately. Work not yet started is skipped; in-flight work is
  * interrupted if `interruptible` is `true`; and if `waits` is `true`, `perform` waits for in-flight work to return
  * before returning to the caller (ensuring borrowed resources such as buffers are no longer in use).
  */
trait WorkOffThread extends AbstractTimerHeapOp, TimeoutOnWake {

  /** Performs the blocking work (on a pool or caller thread), holding any produced result privately until `commit`. */
  protected def work(): Unit

  /** Fast-path hook run on the performer's thread before dispatching work. If the operation can complete without
    * blocking (for example, from a cache hit), performs it and returns `true`; the caller then invokes `commit` and
    * returns immediately.
    */
  protected def workWithoutBlocking(): Boolean = false

  /** Called on the executing thread after `work` succeeds and the operation is claimed, publishing the result to the
    * caller.
    */
  protected def commit(): Unit

  /** Called on the executing thread after `work` succeeds if the operation was already settled (cancelled or timed
    * out), to release any produced resource.
    */
  protected def discard(): Unit = ()

  /** The handle this operation acts on (if any), validated against the performing pool's `HandleOwner`. */
  protected def worksOn: BaseHandle | Null = null

  /** The performing pool's `HandleOwner` (for operations that open handles), set before `work` starts. */
  @volatile private var performerOwner: HandleOwner | Null = null

  protected final def owner: HandleOwner = performerOwner.nn

  /** Whether in-flight work should be interrupted on cancellation or timeout (e.g., for user blocking code). */
  protected def interruptible: Boolean

  /** Whether cancellation or timeout must wait for in-flight work to finish before returning from `perform`. */
  protected def waits: Boolean

  /** Tracks a single off-thread execution of `work` on `BlockingPool`. */
  private final class Run(worker: Worker) extends Runnable {
    private inline val Pending = 0
    private inline val Running = 1
    private inline val Finished = 2
    private inline val Skipped = 3

    private val state = AtomicInteger(Pending)
    private var thread: Thread | Null = null // guarded by this run's monitor, as the two below are
    private var returned = false
    private var waiter: Future.Promise[Unit] | Null = null

    def run(): Unit =
      if state.compareAndSet(Pending, Running) then
        synchronized { thread = Thread.currentThread() }
        var failure: Throwable | Null = null
        try work()
        catch case thrown: Throwable => failure = thrown
          // No interrupt comes after this, and one that came too late for the work is not the next task's.
        synchronized {
          state.set(Finished)
          thread = null
        }
        Thread.interrupted(): Unit
        if claimAtWork() then
          val outcome =
            if failure != null then Failure(failure)
            else
              try
                commit()
                WorkpoolScheduler.SuccessUnit
              catch
                case NonFatal(thrown) => Failure(thrown)
          // On the performer's worker, which resumes it there as it does for any op it completes. A worker that has
          // left takes nothing: then from here.
          if !worker.submit(() => completeFromWork(outcome)) then completeFromWork(outcome)
        else if failure == null then
          try discard()
          catch case NonFatal(_) => ()
        val waiting = synchronized {
          returned = true
          waiter
        }
        if waiting != null then waiting.complete(Success(())): Unit

    /** Stops this run after external settlement: skips work that has not started and interrupts running work if
      * `interrupt` is `true`. Returns `true` if work has already started (or finished).
      */
    def stop(interrupt: Boolean): Boolean =
      if state.compareAndSet(Pending, Skipped) then false
      else
        if interrupt then
          synchronized {
            val running = thread
            if running != null then running.interrupt()
          }
        true

    /** Uncancellably waits until `work` has returned (used when `waits` is `true`). */
    def awaitReturned()(using async: Async): Unit =
      val w = synchronized {
        var p: Future.Promise[Unit] | Null = null
        if !returned then
          p = Future.Promise[Unit]()
          waiter = p
        p
      }
      if w != null then w.awaitResult(using async.withGroup(CompletionGroup.Unlinked)): Unit
  }

  /** Submits `work` to `BlockingPool` and waits for completion. `worker` tracks any deadline and receives completion
    * once `work` finishes.
    */
  final def performOffThread(worker: Worker & Source)(using Async): Unit =
    val owner = worker.handleOwner
    val on = worksOn
    if on != null then owner.check(on)
    performerOwner = owner
    if workWithoutBlocking() then
      commit()
      return
    val run = new Run(worker)
    expose()
    if hasDeadline then holdTimerOn(worker)
    BlockingPool.execute(run)
    try parkUntilSettled()
    catch
      case stopped: Throwable =>
        // A cancel, the time limit, or the work's own failure, by when it has returned and there is nothing to stop.
        if run.stop(interruptible) && waits then run.awaitReturned()
        throw stopped

  /** Coordinates a single in-thread execution of `work` (see `performOnCaller`), handling cancellation and timeout
    * interrupts.
    */
  private final class Here(thread: Thread) extends gears.async.Cancellable {
    private var running = false // guarded by this run's monitor

    def run(): Unit =
      // Settled already by a cancel that came first: the work is skipped, as work not yet begun is.
      if !settled then
        synchronized { running = true }
        var failure: Throwable | Null = null
        try work()
        catch case thrown: Throwable => failure = thrown
          // No interrupt comes after this, and one that came too late for the work is not the performer's to keep.
        synchronized { running = false }
        Thread.interrupted(): Unit
        if claimAtWork() then
          val outcome =
            if failure != null then Failure(failure)
            else
              try
                commit()
                WorkpoolScheduler.SuccessUnit
              catch case NonFatal(thrown) => Failure(thrown)
          completeFromWork(outcome)
        else if failure == null then
          try discard()
          catch case NonFatal(_) => ()

    private def interruptWork(): Unit =
      if interruptible then synchronized { if running then thread.interrupt() }

    /** Handles group cancellation: settles the operation as cancelled (unless already finished) and interrupts work. */
    def cancel(): Unit = if cancelByPerformer() then interruptWork()

    /** Handles deadline expiration: settles the operation as timed out (unless already finished) and interrupts work.
      */
    def expire(): Unit =
      if claimAtDeadline() then
        timerWakeup(System.nanoTime())
        interruptWork()
  }

  /** Runs `work` on the calling thread, for a caller whose thread may block (a virtual thread). No other thread is
    * involved, which makes this the cheapest way to run blocking work.
    *
    * Falls back to `performOffThread` in two cases:
    *   - `waits == false`: the caller must return as soon as the operation is cancelled or times out, without waiting
    *     for `work`. It cannot, when it is the thread running `work`.
    *   - `interruptible`: a cancel or a timeout stops such work by interrupting its thread. A virtual thread blocked in
    *     a call that pins it to its carrier, such as a read of a file or a pipe, does not see the interrupt until the
    *     call returns by itself. The blocking pool's threads are platform threads, which the interrupt wakes at once.
    *
    * Otherwise a cancel or a timeout still settles the operation at once, but this method returns only when `work`
    * does. `worker` fires the deadline, if there is one.
    */
  final def performOnCaller(worker: Worker & Source)(using async: Async): Unit =
    if !waits || interruptible then performOffThread(worker)
    else
      val owner = worker.handleOwner
      val on = worksOn
      if on != null then owner.check(on)
      performerOwner = owner
      if workWithoutBlocking() then
        commit()
        return
      val here = new Here(Thread.currentThread())
      expose()
      val limit =
        if hasDeadline then worker.runAfter(Math.max(deadlineNow - System.nanoTime(), 0L), () => here.expire())
        else null
      try gears.async.cancellationScope(here)(here.run())
      finally if limit != null then limit.cancel()
      parkUntilSettled() // settled by now: this returns its outcome, or throws it

  /** Like `performOnCaller`, for a performer running on a worker thread that must not be blocked: the thread steps out
    * of the worker (handing the worker over to a replacement thread via `Worker.stepOut`), runs `work` directly, and
    * then rejoins via `Worker.comeBack`.
    *
    * This fast path is used only when the worker has no other queued work (so work starts immediately without waking a
    * thread for it). If the worker has other tasks, if `waits` is `false`, or if no replacement thread is available,
    * this falls back to `performOffThread`.
    */
  final def performInPlace(worker: Worker & Source)(using async: Async): Unit =
    if !waits || worker.hasOtherWork then performOffThread(worker)
    else
      val owner = worker.handleOwner
      val on = worksOn
      if on != null then owner.check(on)
      performerOwner = owner
      if workWithoutBlocking() then
        commit()
        return
      // On the worker's heap while this is still its thread; what fires it interrupts the thread that has the work.
      val here = new Here(Thread.currentThread())
      if !worker.stepOut() then performOffThread(worker)
      else
        expose()
        val limit =
          if hasDeadline then worker.runAfter(Math.max(deadlineNow - System.nanoTime(), 0L), () => here.expire())
          else null
        try gears.async.cancellationScope(here)(here.run())
        finally
          if limit != null then limit.cancel()
          // Whatever happened: the future goes no further on a thread that is no worker's.
          worker.comeBack()
        parkUntilSettled() // settled by now: this returns its outcome, or throws it
}

/** Operation wrapping arbitrary blocking code (`Blocking.blocking`): interrupted on cancellation or timeout, and waits
  * for the body to return.
  */
abstract class AbstractBlockingOp(body: () => Unit) extends SingleUseAbstractTimerHeapOp, WorkOffThread {
  protected final def interruptible: Boolean = true
  protected final def waits: Boolean = true
  protected final def work(): Unit = body()
  protected final def commit(): Unit = ()
}

/** Like `AbstractBlockingOp`, writing the returned value into `into` once the operation is claimed. */
abstract class AbstractBlockingValueOp[A <: AnyRef](body: () => A, into: Slot[A])
    extends SingleUseAbstractTimerHeapOp,
      WorkOffThread {
  private var value: A | Null = null

  override def onEntry(): Unit =
    super.onEntry()
    Checks.checkEmpty(into)

  protected final def interruptible: Boolean = true
  protected final def waits: Boolean = true
  protected final def work(): Unit = value = body()
  protected final def commit(): Unit = into.set(value.nn)
}

/** Single-use operation that resolves a host name off-thread (`Resolving.resolve`). Lookups cannot be interrupted and
  * borrow no caller buffers, so cancellation or timeout completes immediately while the background lookup finishes and
  * discards its result.
  *
  * Recent lookups are served immediately on the performer's thread from `ResolveCache`. Lookup results are cached even
  * if the requesting operation was already cancelled or timed out.
  */
abstract class AbstractResolveOp(host: String, into: Slot[List[IpAddress]])
    extends SingleUseAbstractTimerHeapOp,
      WorkOffThread {
  Checks.checkHost(host)

  /** Resolves `host` to a deduplicated list of addresses, or throws `IOException` on failure. May block. */
  protected def lookup(host: String): List[IpAddress]

  private var found: List[IpAddress] = Nil

  override def onEntry(): Unit =
    super.onEntry()
    Checks.checkEmpty(into)

  protected final def interruptible: Boolean = false
  protected final def waits: Boolean = false
  override protected final def workWithoutBlocking(): Boolean =
    val kept = ResolveCache.get(host)
    if kept != null then found = kept
    kept != null

  protected final def work(): Unit =
    val looked = Checks.resolved(host, lookup(host))
    ResolveCache.put(host, looked)
    found = looked

  protected final def commit(): Unit = into.set(found)
}
