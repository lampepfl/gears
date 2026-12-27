package gears.async.io.shareable

import gears.async.io.Slot

/** Single-use operation that runs synchronously in `perform` without waiting or parking (such as opening a handle,
  * creating a pipe, or issuing a non-blocking control call). Backends pair subclasses with `BackendOp.Immediate`.
  */
abstract class ImmediateOp extends SingleUseAbstractTimerHeapOp, TimeoutOnWake {

  /** Executes the operation immediately. `owner` is the performing pool's `HandleOwner`, which owns any handle opened
    * here and against which existing handles must be validated.
    */
  def perform(owner: HandleOwner): Unit
}

/** Single-use operation that closes `handle`, completing immediately if idle or parking until in-flight claimed work
  * finishes (respecting any configured deadline). Backends pair subclasses with `BackendOp.Close`.
  */
abstract class AbstractCloseOp(val handle: BaseHandle)
    extends SingleUseAbstractTimerHeapOp,
      TimeoutOnWake,
      CloseListener {

  /** Event source type of the performing worker, which tracks this operation's timeout. */
  type Source <: EventSource

  /** Closes the handle immediately unless claimed work is still in progress, in which case the caller waits (respecting
    * any configured timeout on `self`).
    */
  final def performClose(self: Source)(using gears.async.Async): Unit =
    self.handleOwner.check(handle)
    var shouldWait = false
    if hasDeadline then
      holdTimerOn(self)
      shouldWait = true
    if !pollClose() then shouldWait = true
    if shouldWait then parkUntilSettled()

  /** Requests closing the handle and returns `true` if it closed immediately. Otherwise, claimed work is still in
    * progress; the last work release will close the handle and notify this operation.
    */
  final def pollClose(): Boolean =
    if handle.requestClose() then true
    else
      handle.onClosed(this)
      false

  /** Callback invoked when asynchronous handle closing finishes. Since this operation is single-use, this corresponds
    * to the waiting performance; if it was already cancelled or timed out, the handle still closes normally.
    */
  final def handleClosed(): Unit =
    if claimAtCloseFire() then completeFromCloseFire(WorkpoolScheduler.SuccessUnit)

  /** Like `handleClosed`, but fails this operation with the failure of the close. */
  final def closeFailed(failure: Throwable): Unit =
    if claimAtCloseFire() then completeFromCloseFire(scala.util.Failure(failure))
}

/** Single-use operation that opens a pipe via `pipe` and stores its read and write ends in `readSlot` and `writeSlot`.
  */
abstract class AbstractMakePipeOp[R <: BaseHandle, W <: BaseHandle](readSlot: Slot[R], writeSlot: Slot[W])
    extends ImmediateOp {

  /** Creates a pipe owned by `owner` and returns `(readEnd, writeEnd)`. Must not leak descriptors if it throws. The
    * caller invokes `open()` on both returned handles.
    */
  protected def pipe(owner: HandleOwner): (R, W)

  /** Validates that both slots are empty before opening the pipe so neither end can leak. */
  override def onEntry(): Unit =
    super.onEntry()
    if !readSlot.isEmpty || !writeSlot.isEmpty then throw new IllegalArgumentException("A pipe needs two empty slots")

  final def perform(owner: HandleOwner): Unit =
    val (read, write) = pipe(owner)
    read.open()
    write.open()
    readSlot.set(read)
    writeSlot.set(write)
}
