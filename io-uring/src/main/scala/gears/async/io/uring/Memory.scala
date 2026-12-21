package gears.async.io
package uring

import gears.async.io.posix.NonBlocking
import gears.async.io.posix.Unblocked

import java.nio.ByteBuffer
import scala.scalanative.memory.PointerBufferOps.given
import scala.scalanative.posix.errno
import scala.scalanative.posix.sys.uio
import scala.scalanative.runtime.ByteArray
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

// - Scala Native's collectors never move a heap array: the kernel may be given a heap buffer's own memory, for as long
//   as its command holds the buffer
private[uring] object Memory {

  /** Whether the kernel can be given `buf`'s own memory: native memory, or a heap array. A read-only buffer has
    * neither.
    */
  def addressable(buf: ByteBuffer): Boolean = buf.hasPointer() || buf.hasArray()

  /** Whether every one of `bufs` with bytes remaining is `addressable`. */
  def allAddressable(bufs: Array[ByteBuffer]): Boolean = {
    var i = 0
    while i < bufs.length && (!bufs(i).hasRemaining() || addressable(bufs(i))) do i += 1
    i == bufs.length
  }

  /** The address of an `addressable` buffer's position. */
  def at(buf: ByteBuffer): Ptr[Byte] =
    if buf.hasPointer() then buf.pointer() + buf.position()
    else buf.array().asInstanceOf[ByteArray].atUnsafe(buf.arrayOffset() + buf.position())

  /** Fills `vectors` with `bufs`' remaining bytes, those with none left out, at most `NonBlocking.MaxBuffers`: their
    * count.
    */
  def fill(vectors: Ptr[uio.iovec], bufs: Array[ByteBuffer]): Int = {
    var count = 0
    var i = 0
    while i < bufs.length && count < NonBlocking.MaxBuffers do {
      val buf = bufs(i)
      if buf.hasRemaining() then {
        val v = vectors + count
        v._1 = at(buf)
        v._2 = buf.remaining().toCSize
        count += 1
      }
      i += 1
    }
    count
  }

  // - main's NonBlocking stages a heap buffer through native memory, and copies it back a byte at a time: these give the
  //   kernel the buffer's own memory, and leave only a read-only one to NonBlocking

  /** A non-blocking read into `buf`: whether it read, or found the end of the stream, rather than having to wait. */
  def read(fd: Int, buf: ByteBuffer): Boolean =
    if !addressable(buf) then !NonBlocking.read(fd, buf).isBlocked
    else {
      val n = Unblocked.read(fd, at(buf), buf.remaining().toCSize)
      if n > 0 then buf.position(buf.position() + n)
      moved(n.toLong, fd, "read from")
    }

  /** A non-blocking write from `buf`: whether it wrote rather than having to wait. */
  def write(fd: Int, buf: ByteBuffer): Boolean =
    if !addressable(buf) then !NonBlocking.write(fd, buf).isBlocked
    else {
      val n = Unblocked.write(fd, at(buf), buf.remaining().toCSize)
      if n > 0 then buf.position(buf.position() + n)
      moved(n.toLong, fd, "write to")
    }

  /** A non-blocking scattering read into `bufs`, as `read`. */
  def readv(fd: Int, bufs: Array[ByteBuffer]): Boolean =
    if !allAddressable(bufs) then !NonBlocking.readv(fd, bufs).isBlocked
    else {
      val vectors = stackalloc[uio.iovec](math.min(bufs.length, NonBlocking.MaxBuffers))
      val n = Unblocked.readv(fd, vectors, fill(vectors, bufs)).toLong
      if n > 0 then NonBlocking.advance(bufs, n)
      moved(n, fd, "read from")
    }

  /** A non-blocking gathering write from `bufs`, as `write`. */
  def writev(fd: Int, bufs: Array[ByteBuffer]): Boolean =
    if !allAddressable(bufs) then !NonBlocking.writev(fd, bufs).isBlocked
    else {
      val vectors = stackalloc[uio.iovec](math.min(bufs.length, NonBlocking.MaxBuffers))
      val n = Unblocked.writev(fd, vectors, fill(vectors, bufs)).toLong
      if n > 0 then NonBlocking.advance(bufs, n)
      moved(n, fd, "write to")
    }

  private def moved(n: Long, fd: Int, what: String): Boolean =
    n >= 0 || {
      val e = errno.errno
      if e != errno.EAGAIN && e != errno.EWOULDBLOCK && e != errno.EINTR then
        throw Results.failed(s"Failed to $what descriptor $fd")
      false
    }
}
