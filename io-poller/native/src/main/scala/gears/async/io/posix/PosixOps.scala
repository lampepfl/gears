package gears.async.io.posix

import gears.async.io.shareable.Moved

import java.nio.ByteBuffer

/** Mixin providing non-blocking POSIX stream read calls for operations on `PosixKernelHandle`s. */
trait PosixReadOps[H <: PosixKernelHandle]:
  protected final def readHandle(handle: H, buf: ByteBuffer): Moved =
    NonBlocking.read(handle.fd, buf)
  protected final def readvHandle(handle: H, bufs: Array[ByteBuffer]): Moved =
    NonBlocking.readv(handle.fd, bufs)

/** Mixin providing non-blocking POSIX stream write calls for operations on `PosixKernelHandle`s. */
trait PosixWriteOps[H <: PosixKernelHandle]:
  protected final def writeHandle(handle: H, buf: ByteBuffer): Moved =
    NonBlocking.write(handle.fd, buf)
  protected final def writevHandle(handle: H, bufs: Array[ByteBuffer]): Moved =
    NonBlocking.writev(handle.fd, bufs)
