package gears.async.io.posix

import _root_.gears.async.io.shareable.AbstractBaseHandle
import _root_.gears.async.io.shareable.BaseReadableHandle
import _root_.gears.async.io.shareable.BaseWritableHandle
import _root_.gears.async.io.shareable.HandleOwner
import _root_.gears.async.io.shareable.HandleState

abstract class PosixKernelHandle(val fd: Int, owner: HandleOwner) extends AbstractBaseHandle(owner):

  /** Hook run during close while `fd` is still open to clean up external resources (e.g., unlinking a bound socket
    * file).
    */
  protected def beforeDescriptorCloses(): Unit = ()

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
