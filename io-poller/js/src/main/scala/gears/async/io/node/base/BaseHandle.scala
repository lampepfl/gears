package gears.async.io.node.base

import gears.async.io.ClosedChannelException
import gears.async.io.shareable
import gears.async.io.shareable.HandleState

import java.io.IOException

/** Type alias for `shareable.CloseListener`, notified when handle close completes. */
type CloseListener = shareable.CloseListener

/** Base handle for the Node.js backend, extending `shareable.AbstractBaseHandle` for lifecycle state and work-claim
  * tracking. Subclasses implement `closeObject` to close the underlying Node I/O object synchronously or via callback.
  *
  * Handles are opened immediately during construction (safe on Node's single thread) and owned by `owner`, which closes
  * any remaining open handles when the run finishes and rejects cross-run use.
  */
abstract class BaseHandle(owner: shareable.HandleOwner) extends shareable.AbstractBaseHandle(owner) {
  import HandleState.*

  open()

  final def isOpen: Boolean = getState == OpenState

  /** Throws `ClosedChannelException` if this handle is not open. */
  final def checkOpen(): Unit = if getState != OpenState then throw new ClosedChannelException()

  /** Returns a `ClosedChannelException` if this handle is not open, or `null` if open. */
  final def failureIfClosed: IOException | Null = if getState != OpenState then new ClosedChannelException() else null

  /** Closes the underlying Node I/O object and associated resources. Returns `true` if closed synchronously, or `false`
    * if closing completes asynchronously (in which case `completeClose` must be called when done).
    */
  protected def closeObject(): Boolean

  final def cleanup()(using ClosePermit): Boolean = {
    val closedNow = closeObject()
    if closedNow then compareAndSetState(ClosingState, ClosedState): Unit
    closedNow
  }

  /** Marks this handle closed and notifies its close listener once. */
  override protected def completeClose(): Unit = {
    compareAndSetState(ClosingState, ClosedState): Unit
    super.completeClose()
  }
}

/** Mixin for Node handles monitored by `NodeSource` via `shareable.AbstractReadinessHandle`. Node callbacks (data,
  * drain, connection, packet arrival) notify waiting operations through `ready`.
  */
trait WaitableHandle extends BaseHandle, shareable.AbstractReadinessHandle {
  type Source = NodeSource.type

  /** Toggles active readiness polling/listening for a direction (`on = true` when an operation starts waiting,
    * `on = false` when reported ready with no waiter).
    */
  protected def listen(read: Boolean, on: Boolean): Unit = ()

  final override def waiterWaits(read: Boolean, listener: NodeSource.type): Unit = listen(read, on = true)

  private[base] final def stopListening(read: Boolean): Unit = listen(read, on = false)

  /** Detaches listening after a single idle report so streams without readers stop pulling data into memory. */
  override protected[io] def idleReportsLimit: Int = 1

  /** Reports read (`read = true`) or write (`read = false`) readiness to `HandleReadiness`, waking waiting
    * operations.
    */
  protected final def ready(read: Boolean): Unit = readiness(read).report(NodeSource, shareable.ReadinessOp.Unknown)
}
