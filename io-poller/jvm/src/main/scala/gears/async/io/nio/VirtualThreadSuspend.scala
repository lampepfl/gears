package gears.async.io.nio

import gears.async.SuspendSupport

import java.util.concurrent.locks.LockSupport
import scala.annotation.unchecked.uncheckedVariance

/** Lock-free single-waiter value handover between two threads using a volatile field and `LockSupport.park`/`unpark`.
  * The giver writes the value before checking for a waiter, and the waiter registers itself before re-checking the
  * value, guaranteeing at least one side observes the other.
  */
private[nio] final class Handover:
  @volatile private var value: Any = Handover.Nothing
  @volatile private var waiter: Thread | Null = null

  def clear(): Unit = value = Handover.Nothing

  def give(data: Any): Unit =
    value = data
    val waiting = waiter
    if waiting != null then LockSupport.unpark(waiting)

  /** Parks until a value is delivered and returns it (leaving it stored). Ignores interrupts while waiting and restores
    * the interrupt flag afterward so `park` does not spin.
    */
  def take(): Any =
    var taken = value
    if taken.asInstanceOf[AnyRef] eq Handover.Nothing then
      var interrupted = false
      waiter = Thread.currentThread()
      try
        taken = value
        while taken.asInstanceOf[AnyRef] eq Handover.Nothing do
          LockSupport.park(this)
          if Thread.interrupted() then interrupted = true
          taken = value
      finally
        waiter = null
        if interrupted then Thread.currentThread().interrupt()
    taken

private[nio] object Handover:
  private val Nothing = new AnyRef

/** `SuspendSupport` implementation backed by virtual threads (similar to Gears' `VThreadSupport`), delegating thread
  * creation to `startThread`. Each boundary runs on its own virtual thread, and suspending parks that thread until
  * resumed with a value.
  */
trait VirtualThreadSuspend extends SuspendSupport:

  /** Starts a virtual thread to execute `body`. */
  protected def startThread(body: Runnable): Unit

  final class ThreadLabel[R] private[VirtualThreadSuspend] ():
    private val result = new Handover

    private[VirtualThreadSuspend] def clearResult(): Unit = result.clear()

    private[VirtualThreadSuspend] def setResult(data: R): Unit = result.give(data)

    private[VirtualThreadSuspend] def waitResult(): R = result.take().asInstanceOf[R]

  type Label[R] = ThreadLabel[R]

  // Outside the boundary a thread waits on the label; inside it, on the suspension.
  final class ThreadSuspension[-T, +R] private[VirtualThreadSuspend] (
      private[VirtualThreadSuspend] val label: ThreadLabel[R] @uncheckedVariance
  ) extends gears.async.Suspension[T, R]:
    private val nextInput = new Handover

    private[VirtualThreadSuspend] def setInput(data: T): Unit = nextInput.give(data)

    // Safe: only the thread that made the suspension reads it.
    private[VirtualThreadSuspend] def waitInput(): T @uncheckedVariance = nextInput.take().asInstanceOf[T]

    override def resume(arg: T): R =
      label.clearResult()
      setInput(arg)
      label.waitResult()

  type Suspension[-T, +R] = ThreadSuspension[T, R]

  override def boundary[R](body: Label[R] ?=> R): R =
    val label = new ThreadLabel[R]()
    startThread { () =>
      val result = body(using label)
      label.setResult(result)
    }
    label.waitResult()

  override def suspend[T, R](body: Suspension[T, R] => R)(using label: Label[R]): T =
    val suspension = new ThreadSuspension[T, R](label)
    val result = body(suspension)
    label.setResult(result)
    suspension.waitInput()

  /** Delivers `arg` to the suspended thread and unparks it; execution resumes on its scheduler. */
  protected final def wake[T, R](suspension: Suspension[T, R], arg: T): Unit =
    suspension.label.clearResult()
    suspension.setInput(arg)

  /** Starts a detached boundary on its own virtual thread without waiting for its result. */
  protected final def startBoundary(body: Label[Unit] ?=> Unit): Unit =
    startThread(() => body(using new ThreadLabel[Unit]()))
