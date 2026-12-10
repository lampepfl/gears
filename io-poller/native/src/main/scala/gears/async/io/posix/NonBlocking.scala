package gears.async.io.posix

import gears.async.io.shareable.Moved

import java.io.IOException
import java.nio.ByteBuffer
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.posix.errno
import scala.scalanative.posix.sys.uio
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import PosixErr.cError

/** Non-blocking POSIX read, write, and accept wrappers returning `Moved` / `-1` instead of throwing on would-block or
  * EOF. Descriptors must already be non-blocking; calls go through `Unblocked` to skip GC safepoint transitions.
  */
object NonBlocking {

  private def wouldBlock: Boolean =
    val err = errno.errno
    err == errno.EAGAIN || err == errno.EWOULDBLOCK || err == errno.EINTR

  /** Accepts a pending connection on non-blocking `serverFd` and ensures the accepted fd is non-blocking. Returns the
    * client fd, or `-1` if none is pending. On macOS/FreeBSD, accepted sockets inherit `O_NONBLOCK` from `serverFd`.
    */
  def accept(serverFd: Int): Int = {
    var clientFd = Unblocked.accept(serverFd, null, null)
    // A connection its client reset while it was queued is gone, not a failure of the listener: the next one, as the
    // JDK's accept does.
    while clientFd < 0 && errno.errno == errno.ECONNABORTED do clientFd = Unblocked.accept(serverFd, null, null)
    if clientFd < 0 then {
      val transient = wouldBlock
      if !transient then throw new IOException(s"Failed to accept connection: ${cError()}")
      -1 // no client was accepted
    } else {
      if !(LinktimeInfo.isMac || LinktimeInfo.isFreeBSD) then Descriptors.setNonBlocking(clientFd)
      clientFd
    }
  }

  /** Non-blocking read from `fd` into `buf`; returns bytes read, `Moved.EndOfStream`, or `Moved.Blocked`. */
  def read(fd: Int, buf: ByteBuffer): Moved =
    NativeBuffer.staged(buf, copyIn = false, copyOut = true)(readAddressable(fd, _))

  private def readAddressable(fd: Int, buf: ByteBuffer): Moved = {
    val read = Unblocked.read(fd, NativeBuffer.atPosition(buf), buf.remaining().toCSize)
    if read < 0 then
      if !wouldBlock then throw new IOException(s"Failed to read from descriptor $fd: ${cError()}")
      Moved.Blocked
    else if read == 0 then Moved.EndOfStream
    else
      NativeBuffer.advance(buf, read.toInt)
      Moved(read.toInt)
  }

  /** Maximum `iovec` entries per `readv`/`writev` call (`IOV_MAX` on macOS/Linux); remaining buffers are handled on
    * subsequent submissions.
    */
  inline val MaxBuffers = 1024

  /** Non-blocking scattering read from `fd` into `bufs` in order via `readv`. */
  def readv(fd: Int, bufs: Array[java.nio.ByteBuffer]): Moved =
    NativeBuffer.staged(bufs, copyIn = false, copyOut = true)(readvAddressable(fd, _))

  private def readvAddressable(fd: Int, bufs: Array[java.nio.ByteBuffer]): Moved = {
    val vectors = stackalloc[uio.iovec](math.min(bufs.length, MaxBuffers))
    val count = fill(vectors, bufs)
    val read = Unblocked.readv(fd, vectors, count)
    if read < 0 then
      if !wouldBlock then throw new IOException(s"Failed to read from descriptor $fd: ${cError()}")
      Moved.Blocked
    else if read == 0 then Moved.EndOfStream
    else
      advance(bufs, read.toLong)
      Moved.of(read.toLong)
  }

  /** Non-blocking gathering write from `bufs` in order to `fd` via `writev`. */
  def writev(fd: Int, bufs: Array[java.nio.ByteBuffer]): Moved =
    NativeBuffer.staged(bufs, copyIn = true, copyOut = false)(writevAddressable(fd, _))

  private def writevAddressable(fd: Int, bufs: Array[java.nio.ByteBuffer]): Moved = {
    val vectors = stackalloc[uio.iovec](math.min(bufs.length, MaxBuffers))
    val count = fill(vectors, bufs)
    val written = Unblocked.writev(fd, vectors, count)
    if written < 0 then {
      if !wouldBlock then throw new IOException(s"Failed to write to descriptor $fd: ${cError()}")
      Moved.Blocked
    } else {
      advance(bufs, written.toLong)
      Moved.of(written.toLong)
    }
  }

  /** Populates up to `MaxBuffers` entries in `vectors` from the non-empty buffers in `bufs`; returns the count
    * filled.
    */
  def fill(vectors: Ptr[uio.iovec], bufs: Array[java.nio.ByteBuffer]): Int = {
    var count = 0
    var i = 0
    while i < bufs.length && count < MaxBuffers do {
      val buf = bufs(i)
      if buf.hasRemaining() then {
        val v = vectors + count
        v._1 = NativeBuffer.atPosition(buf)
        v._2 = buf.remaining().toCSize
        count += 1
      }
      i += 1
    }
    count
  }

  /** Advances the positions of `bufs` in order by a total of `bytes`, filling each buffer to its limit before moving to
    * the next.
    */
  def advance(bufs: Array[java.nio.ByteBuffer], bytes: Long): Unit = {
    var left = bytes
    var i = 0
    while left > 0 && i < bufs.length do {
      val n = math.min(left, bufs(i).remaining().toLong).toInt
      if n > 0 then NativeBuffer.advance(bufs(i), n)
      left -= n
      i += 1
    }
  }

  /** Non-blocking write from `buf` to `fd`; returns bytes written or `Moved.Blocked`. */
  def write(fd: Int, buf: ByteBuffer): Moved =
    NativeBuffer.staged(buf, copyIn = true, copyOut = false)(writeAddressable(fd, _))

  private def writeAddressable(fd: Int, buf: ByteBuffer): Moved = {
    val written = Unblocked.write(fd, NativeBuffer.atPosition(buf), buf.remaining().toCSize)
    if written < 0 then {
      if !wouldBlock then throw new IOException(s"Failed to write to descriptor $fd: ${cError()}")
      Moved.Blocked
    } else {
      NativeBuffer.advance(buf, written.toInt)
      Moved(written.toInt)
    }
  }
}
