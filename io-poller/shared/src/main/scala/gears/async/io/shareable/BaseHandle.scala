package gears.async.io.shareable

import gears.async.io.ClosedChannelException

import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal

/** Base lifecycle contract for an I/O handle owned by a [[HandleOwner]].
  *
  * Manages opening, thread-safe work claiming ([[claimWork]] / [[releaseWork]]), and coordinated closing
  * ([[requestClose]] / [[onClosed]]) backed by [[HandleState.Holder]], ensuring underlying resources are not released
  * while operations are in flight. Handles whose operations wait for readiness further extend [[ReadinessHandle]].
  */
trait BaseHandle extends HandleState.Holder:

  /** The `HandleOwner` of the run that opened this handle; only operations in that run may use it. */
  def owner: HandleOwner

  /** Registers this handle with its owner and marks it open for use. Must be called once by the creating operation
    * after full construction; after this point the pool may close the handle from any thread.
    */
  def open(): Unit
  def requestClose(): Boolean

  /** Registers `owner` to be notified once the handle finishes closing, or notifies it immediately if already closed.
    * Intended for the caller whose `requestClose` started the close and returned `false`; at most one listener may be
    * registered.
    */
  def onClosed(owner: CloseListener): Unit
  def claimWork(): Unit
  def releaseWork(): Unit

/** A handle whose operations wait for readiness, declaring the event source type that can monitor it and its
  * per-direction readiness state. Handles whose operations never wait for readiness (such as files handled off-thread)
  * only extend `BaseHandle`.
  */
trait ReadinessHandle extends BaseHandle:

  /** The event source type that can listen for this handle (typically its backend's workers, which accept it as an
    * `EventSource.Handle`). Waiting operations retrieve the listening source at this type so they can register their
    * timeout on it.
    */
  type Source <: EventSource { type Handle >: ReadinessHandle.this.type }

  /** Returns the readiness state for reads (`read = true`) or writes (`read = false`), tracking waiting operations and
    * the listening event source.
    */
  def readiness(read: Boolean): HandleReadiness[Source]

/** Marker trait for a [[BaseHandle]] supporting stream reads (used to type-constrain shared read operations such as
  * [[AbstractStreamReadOp]]).
  */
trait BaseReadableHandle extends BaseHandle

/** Marker trait for a [[BaseHandle]] supporting stream writes (used to type-constrain shared write operations such as
  * [[AbstractStreamWriteOp]]).
  */
trait BaseWritableHandle extends BaseHandle

/** Callback notified by whichever thread finishes closing a handle. */
trait CloseListener:
  def handleClosed(): Unit

  /** Called instead of `handleClosed` when closing failed. The handle still counts as closed and is not closed again.
    */
  def closeFailed(failure: Throwable): Unit

object AbstractBaseHandle:
  /** The outcome of a finished close: `failure` is what it failed with, or `null` if it succeeded. */
  private[shareable] final class Closed(failure: Throwable | Null):
    def tell(owner: CloseListener): Unit =
      if failure == null then owner.handleClosed() else owner.closeFailed(failure)

/** Base implementation of [[BaseHandle]] providing the atomic lifecycle, work-claim, and close-notification protocol.
  *
  * Subclasses implement [[cleanup]] to release underlying resources once no work is in flight (invoked either
  * immediately by [[requestClose]] or by the final [[releaseWork]]); asynchronous cleanups return `false` and call
  * [[completeClose]] once finished. Readiness-based handles mix in [[AbstractReadinessHandle]].
  *
  * @param owner
  *   the [[HandleOwner]] of the run that opened this handle.
  */
abstract class AbstractBaseHandle(val owner: HandleOwner) extends BaseHandle:
  import HandleState.{ClosedState, ClosingState, OpenState, UnenteredState}

  opaque type ClosePermit = Unit

  /** Performs final cleanup of the handle and releases its underlying resources. Returns `true` if the handle is now
    * closed, or `false` if completion is asynchronous and requires a listener.
    */
  def cleanup()(using ClosePermit): Boolean

  final private def closeHandle()(using ClosePermit): Boolean =
    val closedSync =
      try
        // First, before anything is released: whoever waits fails, and whatever listens for the handle drops it.
        releaseWaiters()
        cleanup()
      catch
        // The handle will not get any more closed than this: tell whoever waits for it, rather than leave them waiting.
        case NonFatal(e) =>
          compareAndSetState(ClosingState, ClosedState): Unit
          closeFailure = e
          completeClose()
          throw e
    if closedSync then
      assert(getState == ClosedState)
      completeClose()
    closedSync

  /** Called while closing, before `cleanup`, to fail any operations waiting on this handle. */
  protected[shareable] def releaseWaiters(): Unit = ()

  /** Tracks the close completion listener: `null` initially, the waiting `CloseListener` once registered, or `Closed`
    * once closing finishes (whichever happens first). The listener is notified exactly once by whichever arrives
    * second.
    */
  private val closeListener = AtomicReference[CloseListener | AbstractBaseHandle.Closed | Null](null)

  // What closing failed with. Set by the thread that completes the close, before completing it.
  private var closeFailure: Throwable | Null = null

  /** Finalizes closure by unregistering this handle from `owner` and notifying the registered [[CloseListener]] (or
    * recording completion for a later [[onClosed]] call). Called automatically when [[cleanup]] returns `true`, or by
    * subclasses after an asynchronous [[cleanup]] finishes and transitions the state to [[HandleState.ClosedState]].
    */
  protected def completeClose(): Unit =
    owner.closed(this)
    val closed = new AbstractBaseHandle.Closed(closeFailure)
    closeListener.getAndSet(closed) match
      case owner: CloseListener => closed.tell(owner)
      case _                    => ()

  final def onClosed(owner: CloseListener): Unit =
    if !closeListener.compareAndSet(null, owner) then
      closeListener.get() match
        case closed: AbstractBaseHandle.Closed => closed.tell(owner)
        case _ => throw new IllegalStateException("A close already has its owner waiting")

  final def open(): Unit =
    if compareAndSetState(UnenteredState, OpenState) then owner.opened(this)
    else throw new IllegalStateException("Handle is already open or closed")

  final def claimWork(): Unit =
    claimIfOpen() match
      case OpenState                  => ()
      case ClosedState | ClosingState => throw new ClosedChannelException()
      case UnenteredState             => throw new IOException("Handle is not open")

  /** Releases work claimed via `claimWork`, even if the handle is already closing; the last release on a closing handle
    * finishes closing it. If closing fails, whoever asked for the close is told, not the caller.
    */
  final def releaseWork(): Unit =
    if releaseClaimed() then
      given ClosePermit = ()
      try closeHandle(): Unit
      catch case NonFatal(_) => ()

  final def requestClose(): Boolean =
    val begun = beginClose()
    begun.found match
      case OpenState =>
        if begun.idle then
          given ClosePermit = ()
          closeHandle()
        else false // the last work released closes it
      // Closing is done once: a second close fails as any op on a closed handle does.
      case ClosingState | ClosedState => throw new ClosedChannelException()
      case UnenteredState             => throw new IllegalStateException("Handle is not open")

/** Mixin providing per-direction `HandleReadiness` state (one for reads, one for writes) for handles whose operations
  * wait for readiness. Closing the handle fails all waiting operations.
  */
trait AbstractReadinessHandle extends AbstractBaseHandle, ReadinessHandle:

  /** Whether waiting operations for the given direction are queued in order (as for listener accepts and datagram
    * receives/sends) rather than allowing only one waiter at a time (as for stream reads and writes). Queried once per
    * direction during construction and must return a constant value.
    */
  protected def queuesWaiters(read: Boolean): Boolean = false

  private def readinessOf(read: Boolean): HandleReadiness[Source] =
    if queuesWaiters(read) then WaiterQueue[Source](this, read) else SingleWaiter[Source](this, read)

  private val reads = readinessOf(read = true)
  private val writes = readinessOf(read = false)

  final def readiness(read: Boolean): HandleReadiness[Source] = if read then reads else writes

  /** Returns whether `op` may wait while `pending` is recorded as the current waiter. By default only one operation may
    * wait in each direction; a waiter that has already settled (but has not yet been cleared by its performer) is no
    * longer waiting and yields to the new operation.
    */
  protected[shareable] def acceptsWaiter(read: Boolean, op: ReadinessOp, pending: ReadinessOp | Null): Boolean =
    pending == null || pending.settled

  /** Hook invoked when an operation begins waiting for readiness in the given direction with `listener` monitoring this
    * handle. Used by handles whose readiness cannot be detected directly by `listener` and must be reported externally
    * via `EventSource.reportLater`. Called on the waiting operation's thread with no lock held.
    */
  def waiterWaits(read: Boolean, listener: Source): Unit = ()

  // What the handle's readiness asks of a listener, asked here, where the handle is known to be one the listener takes.

  private[shareable] final def listenedForBy(source: Source, read: Boolean): Unit = source.startListening(this, read)

  private[shareable] final def noLongerListenedForBy(source: Source, read: Boolean): Unit =
    source.stopListening(this, read)

  private[shareable] final def forgottenBy(source: Source): Unit = source.forgetHandle(this)

  /** Maximum number of consecutive readiness notifications with no waiting operation before the handle detaches from
    * its listener. Below this limit, waiting operations avoid re-registration syscalls; above it, the handle is treated
    * as usually ready so idle notifications do not wake the listener unnecessarily or pin the next wait to a busy
    * worker.
    */
  protected[io] def idleReportsLimit: Int = 16

  /** Fails all waiting operations and detaches from readiness listeners while the descriptor is still owned by this
    * handle; kernel registrations are removed when the descriptor is closed.
    */
  override protected[shareable] def releaseWaiters(): Unit =
    reads.failWaiters()
    writes.failWaiters()
    reads.forgetListener()
    writes.forgetListener()
