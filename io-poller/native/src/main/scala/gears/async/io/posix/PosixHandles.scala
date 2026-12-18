package gears.async.io.posix

import gears.async.io.shareable.{AbstractBaseHandle, HandleOwner, HandleState}

/** Base handle backed by a POSIX file descriptor.
  *
  * Synchronously closes [[fd]] during [[cleanup]] once all claimed work finishes, running [[beforeDescriptorCloses]]
  * first so subclasses can clean up associated resources (such as unlinking bound Unix socket files or unregistering
  * watchers) before the descriptor number can be reused.
  *
  * @param fd
  *   the underlying POSIX file descriptor owned by this handle
  * @param owner
  *   the [[HandleOwner]] of the run that opened this handle
  */
abstract class PosixKernelHandle(val fd: Int, owner: HandleOwner) extends AbstractBaseHandle(owner):

  /** Hook run during close while `fd` is still open to clean up external resources (e.g., unlinking a bound socket
    * file).
    */
  protected def beforeDescriptorCloses(): Unit = ()

  /** Runs [[beforeDescriptorCloses]], closes [[fd]] via `Descriptors.closeHandle`, and transitions the handle state
    * from [[HandleState.ClosingState]] to [[HandleState.ClosedState]]. Always returns `true` (synchronous close).
    */
  final def cleanup()(using ClosePermit): Boolean =
    try beforeDescriptorCloses()
    finally Descriptors.closeHandle(fd)
    if !compareAndSetState(HandleState.ClosingState, HandleState.ClosedState) then
      throw new IllegalStateException("Concurrent cleanup detected")
    true

/** Mixin for pipe-creation operations that opens a POSIX pipe and wraps its descriptors into handles `R` and `W`. */
trait PosixPipeOpener[R, W]:
  def makeReadableHandle(fd: Int, owner: HandleOwner): R
  def makeWritableHandle(fd: Int, owner: HandleOwner): W

  protected final def pipe(owner: HandleOwner): (R, W) =
    val (readFd, writeFd) = Descriptors.pipe()
    (makeReadableHandle(readFd, owner), makeWritableHandle(writeFd, owner))
