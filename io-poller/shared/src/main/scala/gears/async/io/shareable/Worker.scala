package gears.async.io.shareable

import gears.async.Async
import gears.async.Cancellable
import gears.async.Suspension
import gears.async.io.shareable.TimerHeap.TimerOp
import gears.async.io.shareable.WorkpoolScheduler.WorkerThread

import scala.util.control.NonFatal

/** Single worker in a pool: a thread owning a timer heap, a task inbox, a local queue of continuations ready to resume,
  * and a poller-backed `EventSource`. Its loop repeatedly fires due timers, resumes ready continuations, runs inbox
  * tasks, and waits on its poller for the earliest of an I/O event, timer deadline, or wake-up. When idle, it steals
  * tasks from overloaded workers (`Inbox`).
  *
  * @param handleOwner
  *   the pool's shared `HandleOwner` owning all handles opened on this worker.
  */
abstract class Worker(val id: Int, final val handleOwner: HandleOwner) extends TimerHeapImpl, EventSource {

  /** The operation type performed by this worker's pool. */
  type Op <: TimerOp

  /** Timers held in this worker's heap: pool operations and scheduled `DoAfter` runnables. */
  type Timer = Op | Worker.DoAfter

  /** Pending tasks submitted to this worker; idle workers may steal from it when surplus is declared. */
  private val inbox = new Inbox

  /** Coalesces cross-thread wake-ups: set when an external thread submits a task and cleared at the start of a turn
    * before draining the inbox, so additional submissions in the meantime skip redundant wake-ups.
    */
  private val wakePending = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Submits `task` to this worker's inbox; returns `false` if the worker has already exited `loop`. */
  def submit(task: Runnable): Boolean = {
    inbox.add(task): Unit
    if wakePending.compareAndSet(false, true) then wake()
    !exited || !inbox.takeBack(task)
  }

  /** Enqueues `task` from this worker's own thread without waking the poller. */
  private[shareable] def spawnLocal(task: Runnable): Unit = {
    // One task, or a pair, which most often work with each other, the worker comes to as soon as what it is running
    // lets go. A third behind them is worth another worker's while, and is what gets a thief called if what is
    // running keeps the worker.
    val behindOthers = inbox.add(task) > 1
    if behindOthers then askForThief()
  }

  /** Called by idle worker `thief` on its own thread to steal half of this worker's surplus tasks into `thief.inbox`,
    * returning one task to run immediately or `null` (see `Inbox.takeHalfInto`).
    */
  private[shareable] def takeHalfFor(thief: Worker): Runnable | Null = inbox.takeHalfInto(thief.inbox)

  /** Thread-safe count of surplus tasks available for stealing from this worker. */
  private[shareable] def spare: Int = inbox.spare

  /** Number of loop turns started by this worker, sampled by the starvation monitor to detect stalled workers. Written
    * only by the worker thread (non-volatile, polled periodically).
    */
  private var turns = 0L

  private[shareable] def turnsBegun: Long = turns

  /** Whether the inbox currently contains waiting tasks. */
  private[shareable] def hasQueued: Boolean = !inbox.isEmpty

  /** Returns whether this worker has externally visible pending work at `now` (queued inbox tasks or a due timer).
    * Unpolled handle events and local `ready` continuations are not visible from other threads.
    */
  private[shareable] def hasWaiting(now: Long): Boolean =
    hasQueued || {
      val deadline = peekNextDeadline()
      deadline >= 0 && deadline - now <= 0
    }

  /** Called by the starvation monitor to migrate all queued inbox tasks from this stalled worker to `other` in FIFO
    * order. Returns the number of tasks moved; timers and local `ready` continuations remain on this worker.
    */
  private[shareable] def moveQueuedTo(other: Worker): Int = {
    var moved = 0
    var more = inbox.size
    while more > 0 do
      val task = inbox.take()
      if task == null then more = 0
      else if other.submit(task) then
        moved += 1
        more -= 1
      else
        // The pool is shutting down, and `other` has left: back where it was, for this worker to run as it leaves.
        inbox.add(task): Unit
        more = 0
    moved
  }

  /** Hook installed by the scheduler before startup to steal a task from another worker's inbox, or return `null`. */
  private[shareable] var steal: () => Runnable | Null = () => null

  /** Hook installed by the scheduler before startup to wake a parked idle worker. */
  private[shareable] var callThief: () => Unit = () => ()

  /** Hook installed by the scheduler before startup reporting whether any idle worker is currently parked. */
  private[shareable] var thiefWaits: () => Boolean = () => false

  /** Worker thread only: if `ready` exceeds `SharedBacklog` and an idle worker is parked, moves the newer half of ready
    * continuations into `inbox` for stealing and wakes an idle worker. Migrated futures return naturally on their next
    * waiting operation on a handle monitored here.
    */
  private def shareBacklog(): Unit =
    if ready.size > Worker.SharedBacklog && thiefWaits() then
      var share = ready.size / 2
      val shared = new Array[Runnable](share)
      while share > 0 do
        share -= 1
        shared(share) = ready.pollLast().nn
      var i = 0
      while i < shared.length do
        inbox.add(shared(i)): Unit
        i += 1
      askForThief()

  /** Worker thread only: whether an idle worker has already been woken during this turn. At most one thief is woken per
    * turn (when a backlog forms or tasks remain at turn end), keeping manageable load local while gradually spreading
    * excess work.
    */
  private var thiefAsked = false

  private def askForThief(): Unit =
    inbox.declareSurplus()
    if !thiefAsked then
      thiefAsked = true
      callThief()

  /** Whether this worker is currently parked (or about to park) with no pending work. */
  @volatile private var parked = false

  private[shareable] def isParked: Boolean = parked

  private[shareable] def wakeIfParked(): Boolean =
    if parked then
      parked = false // so that the next call wakes another
      wake()
      true
    else false

  /** Worker thread only: count of consecutive non-suspending operations performed since the last turn or yield. */
  private var opsThisRun = 0

  /** Increments `opsThisRun` and returns `true` once `WorkpoolScheduler.OpBudget` is exceeded, signaling the caller to
    * yield.
    */
  private[shareable] def opBudgetSpent(): Boolean =
    opsThisRun += 1
    if opsThisRun > WorkpoolScheduler.OpBudget then
      opsThisRun = 0
      true
    else false

  /** Worker thread only: temporarily forces `isEmpty` to return `false` during a non-blocking poll. */
  private var pollOnly = false

  /** Set to request shutdown; the worker drains its inbox and exits `loop`. */
  @volatile private var stopped = false

  /** Set when the worker exits `loop` so concurrent `submit` calls can retract tasks submitted too late. */
  @volatile private var exited = false

  private[shareable] def stop(): Unit = {
    stopped = true
    wake()
  }

  private class Continuation[T, R](val suspension: Suspension[T, R], val value: T) extends Runnable:
    def run(): Unit = {
      val _ = suspension.resume(value)
    }

  /** Worker thread only: continuations queued to resume immediately after the current listener returns, prioritized
    * ahead of remaining timers and inbox tasks. Declared before thread startup.
    */
  private val ready = new java.util.ArrayDeque[Continuation[?, ?]]

  /** Push into prioritized resume queue. */
  private[shareable] def resumeNext[T, R](suspension: Suspension[T, R], value: T): Unit =
    ready.addLast(Continuation(suspension, value))

  /** The thread currently driving this worker's loop, timers, and poller. Set by the scheduler at startup and updated
    * whenever the current driver steps out (`stepOut`).
    */
  @volatile private[shareable] var driver: WorkerThread | Null = null

  /** Hook installed by the scheduler before startup to assign a replacement driver thread when the current driver steps
    * out; throws if no replacement thread is available.
    */
  private[shareable] var handOver: () => Unit = () => throw new IllegalStateException("No thread to hand over to")

  /** Generation counter incremented each time this worker is handed off to a new driver thread. `loop` snapshots this
    * value on entry and exits immediately if it changes, since another thread now owns all worker-local state.
    */
  private var drives = 0

  /** Hands this worker off to a replacement driver thread before a running future blocks (e.g., for user blocking code
    * or file I/O), allowing other tasks, timers, and handle events to continue unaffected. Returns `true` on success,
    * or `false` if no replacement thread was available (in which case the caller remains on this worker).
    *
    * Once stepped out, the calling thread no longer drives any worker and must only use thread-safe APIs. After the
    * blocking call returns, the future must call `comeBack` to suspend and resume back on the worker; suspending
    * unwinds the stepped-out thread into its old `loop`, which detects the changed `drives` generation and exits.
    */
  private[shareable] def stepOut(): Boolean = {
    val me = Thread.currentThread()
    if driver ne me then false
    else
      val thread = me.asInstanceOf[WorkerThread]
      thread.worker = null
      drives += 1
      try
        handOver()
        true
      catch
        case NonFatal(_) =>
          // Nobody else drives it: this thread still does, as if it had never stepped out.
          drives -= 1
          thread.worker = this
          driver = thread
          false
  }

  /** Worker thread only: whether there are other queued tasks or ready continuations besides the currently running one.
    */
  private[shareable] def hasOtherWork: Boolean = !inbox.isEmpty || !ready.isEmpty()

  /** Called by a future after `stepOut` once its blocking call has returned: uncancellably suspends and reschedules the
    * future onto this worker (whichever thread now drives it) so user code never continues on the detached thread.
    */
  private[shareable] def comeBack()(using async: Async): Unit = {
    val worker = this
    val back = new Async.Source[Unit] {
      def poll(k: gears.async.Listener[Unit]): Boolean = false
      def onComplete(k: gears.async.Listener[Unit]): Unit =
        // On the worker, which resumes the future there as it does any waiter it completes. A worker that has left
        // takes nothing: then from here, which gives it to whichever worker will have it.
        if !worker.submit(() => k.completeNow((), this): Unit) then k.completeNow((), this): Unit
      def dropListener(k: gears.async.Listener[Unit]): Unit = ()
    }
    async.withGroup(gears.async.CompletionGroup.Unlinked).await(back)
  }

  /** Performs `op` on this worker; when this returns, the operation has completed (or thrown its failure). */
  def performOp(op: Op)(using Async): Unit

  /** Submits a readiness report as a task so it executes on this worker's thread. */
  override def reportLater(handle: Handle, read: Boolean): Unit =
    submit(() => handle.readiness(read).report(this, ReadinessOp.Unknown)): Unit

  /** Creates a `DoAfter` timer scheduled on this worker's timer heap. */
  override protected def makeSchedule(nanos: Long, body: Runnable): Worker.DoAfter =
    Worker.DoAfter(this, TimerHeap.deadlineAfter(nanos), body)

  def isEmpty(): Boolean = inbox.isEmpty && ready.isEmpty() && !pollOnly

  /** Runs `body` without letting exceptions kill the worker thread (which owns its timers and inbox). Any uncaught
    * exception is forwarded to the thread's uncaught exception handler; fatal errors additionally cancel the program
    * via `onFatal` (see `WorkpoolScheduler.rootGroup`).
    */
  private inline def guarded(inline body: Unit): Unit =
    try body
    catch
      case failure: Throwable =>
        reportFailure(failure)
        if !NonFatal(failure) then onFatal(failure)

  /** Hook installed by the scheduler before startup to handle fatal errors (cancelling the program). */
  private[shareable] var onFatal: Throwable => Unit = _ => ()

  /** Handles permanent poller failure: without readiness events, waiting operations would hang forever, so the failure
    * is reported and cancels the program via `onFatal` while this worker keeps running tasks and timers so the program
    * can unwind.
    */
  override protected def pollerFailed(failure: Throwable): Unit = {
    reportFailure(failure)
    onFatal(failure)
  }

  private def reportFailure(failure: Throwable): Unit = {
    val current = Thread.currentThread()
    // A handler that throws must not take the worker with it either.
    try current.getUncaughtExceptionHandler().uncaughtException(current, failure)
    catch case _: Throwable => failure.printStackTrace()
  }

  /** Resumes up to a bounded batch of `ready` continuations so mutually resuming tasks cannot starve timers or the
    * inbox. Returns `true` if this thread still drives the worker afterward (a resumed future may have called
    * `stepOut`).
    */
  private def runReady(drive: Int): Boolean = {
    var readyBudget = 32
    while readyBudget > 0 do
      val continuation = ready.pollFirst()
      if continuation == null then readyBudget = 0
      else
        guarded(continuation.run())
        if drives != drive then return false
        readyBudget -= 1
    true
  }

  /** Fires all timers due by `now`, resuming each waiter before popping the next timer so a resumed waiter can still
    * cancel or update subsequent timers.
    */
  private def fireTimers(now: Long, drive: Int): Boolean = {
    var timerBudget = 32
    while timerBudget > 0 do
      val timer = nextReadyTimer(now)
      if timer == null then timerBudget = 0
      else
        guarded(timer.timerWakeup(now))
        if !runReady(drive) then return false
        timerBudget -= 1
    true
  }

  private def drainInbox(drive: Int): Boolean = {
    var inboxBudget = 32
    while inboxBudget > 0 do
      val task = inbox.take()
      if task == null then inboxBudget = 0
      else
        guarded(task.run())
        if drives != drive || !runReady(drive) then return false
        inboxBudget -= 1
    true
  }

  /** Main worker event loop on the current driver thread. Runs until the worker stops permanently or a running future
    * steps out (`stepOut`), after which this thread touches no worker state and returns as soon as that future yields.
    */
  def loop(): Unit = {
    val drive = drives
    setDrivingThread(Thread.currentThread())
    while !stopped || !isEmpty() do
      turns += 1
      if wakePending.get() then wakePending.set(false)
      val now = System.nanoTime()
      shareBacklog()
      if !fireTimers(now, drive) || !runReady(drive) || !drainInbox(drive) then return
      // `stop`'s wake-up may have been spent while the inbox was still draining.
      if !stopped then
        // More than a turn's worth, and more than the task or two that a turn's budget may leave for the next.
        if inbox.size > 2 then askForThief()
        else inbox.clearSurplus()
        val stolen = if isEmpty() then steal() else null
        if stolen != null then
          // More came with it than this worker comes to at once: another with nothing to do takes half of those, or of
          // what is left where they came from, before this one runs any. So a backlog reaches every worker in the time
          // it takes to wake them, not a worker a turn.
          if inbox.size > 1 then askForThief()
          guarded(stolen.run())
          if drives != drive || !runReady(drive) then return
          // Its own handles' events still get their turn, without waiting: there may be more to take.
          pollOnly = true
          try guarded(waitForDeadline(peekNextDeadline()))
          finally pollOnly = false
        else
          parked = isEmpty()
          try guarded(waitForDeadline(peekNextDeadline()))
          finally parked = false
      thiefAsked = false
      opsThisRun = 0
    exited = true
    // A task added before `exited` showed is either run here or taken back by `submit`, never lost.
    while !isEmpty() do if !drainInbox(drive) || !runReady(drive) then return
    close()
  }
}

object Worker {

  /** Threshold of local `ready` continuations above which half are shared with an idle worker. */
  inline val SharedBacklog = 4

  final class DoAfter(val owner: Worker, val deadlineNow: Long, body: Runnable) extends TimerOp, Cancellable {
    @volatile private var cancelled = false
    def timerWakeup(actAfter: Long): Unit = {
      if !cancelled then body.run()
    }
    def cancel(): Unit = {
      cancelled = true
      owner.removeTimer(this): Unit
    }

    /** Called under the heap lock when due; returns `true` if not cancelled, granting the heap the claim to run it. */
    def claimAtDeadline(): Boolean = !cancelled
  }
}
