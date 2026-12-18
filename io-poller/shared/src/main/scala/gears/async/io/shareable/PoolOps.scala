package gears.async.io.shareable

import gears.async.Async

import java.io.IOException

/** Base event source for a pool backend worker (a `Selector` on the JVM, or kqueue/epoll on Scala Native).
  *
  * Also handles permanent poll failure via `giveUp`: once given up, the worker parks directly until its next deadline
  * or wake-up instead of polling, allowing timers and tasks to keep running so the program can unwind cleanly (no
  * further readiness events are reported).
  */
trait PoolSource extends Poller, EventSource {

  @volatile private var gaveUp = false

  /** Whether the underlying event queue has permanently failed and been abandoned. */
  protected final def hasGivenUp: Boolean = gaveUp

  /** Thread currently driving this poller; unparked on wake-up when operating without an event queue. */
  @volatile private var waitingThread: Thread | Null = null

  override protected def setDrivingThread(thread: Thread): Unit = waitingThread = thread

  /** Marks the event queue as permanently failed and notifies the owner via `pollerFailed` (once). */
  protected final def giveUp(failure: IOException): Unit = {
    gaveUp = true
    pollerFailed(failure)
  }

  /** Unparks the worker thread when waiting without an event queue. */
  protected final def wakeWaiting(): Unit = {
    val thread = waitingThread
    if thread != null then java.util.concurrent.locks.LockSupport.unpark(thread)
  }

  /** Parks the worker thread without an event queue: returns immediately if `timeout == 0`, parks for up to `timeout`
    * nanoseconds if positive, or parks indefinitely until woken if negative.
    */
  protected final def waitWithoutQueue(timeout: Long): Unit =
    if timeout > 0 then java.util.concurrent.locks.LockSupport.parkNanos(this, timeout)
    else if timeout < 0 then java.util.concurrent.locks.LockSupport.park(this)
}

/** Worker for a pool backend that executes backend operations via `OpPerformer`. */
abstract class PoolOpWorker[S <: PoolSource](id: Int, owner: HandleOwner) extends Worker(id, owner), OpPerformer[S] {
  self: S =>
  type Op <: BackendOp[S]

  override final def performOp(op: Op)(using Async): Unit = op.performOn(this)
}
