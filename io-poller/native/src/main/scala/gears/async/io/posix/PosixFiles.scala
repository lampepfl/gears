package gears.async.io
package posix

import java.io.IOException
import java.nio.ByteBuffer
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import PosixErr.cError

/** Blocking POSIX file I/O helpers (`pread`, `pwrite`, `fsync`) using posixlib's `@blocking` bindings so GC safepoints
  * do not wait on disk I/O. Must only be called on threads permitted to block, never on an I/O worker thread.
  */
object PosixFiles {

  /** Reads from `fd` at `offset` into `buf` (advancing its position). Returns bytes read, or `0` at EOF. */
  def readAt(fd: Int, buf: ByteBuffer, offset: Long): Int =
    NativeBuffer.staged(buf, copyIn = false, copyOut = true) { b =>
      val read = unistd.pread(fd, NativeBuffer.atPosition(b), b.remaining().toCSize, offset.toSize)
      if read < 0 then throw new IOException(s"Failed to read descriptor $fd at $offset: ${cError()}")
      NativeBuffer.advance(b, read.toInt)
      read.toInt
    }

  /** Writes from `buf` (advancing its position) to `fd` at `offset`. Returns bytes written. */
  def writeAt(fd: Int, buf: ByteBuffer, offset: Long): Int =
    NativeBuffer.staged(buf, copyIn = true, copyOut = false) { b =>
      val written = unistd.pwrite(fd, NativeBuffer.atPosition(b), b.remaining().toCSize, offset.toSize)
      if written < 0 then throw new IOException(s"Failed to write descriptor $fd at $offset: ${cError()}")
      NativeBuffer.advance(b, written.toInt)
      written.toInt
    }

  def sync(fd: Int): Unit =
    if unistd.fsync(fd) < 0 then throw new IOException(s"Failed to sync descriptor $fd: ${cError()}")
}
