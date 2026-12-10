package gears.async.io.posix

import java.nio.ByteBuffer
import scala.scalanative.memory.PointerBuffer
import scala.scalanative.memory.PointerBufferOps.given
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Pointer-backed `ByteBuffer` helpers over Scala Native `Zone` memory. Because `ByteBuffer.allocateDirect` is
  * heap-backed on Scala Native, `PointerBuffer.wrap` is used to obtain kernel-addressable buffers tied to a `Zone`'s
  * lifetime.
  */
object NativeBuffer {

  def allocate(capacity: Int)(using Zone): ByteBuffer = {
    require(capacity > 0, "Buffer capacity must be positive")
    PointerBuffer.wrap(alloc[Byte](capacity), capacity)
  }

  /** A buffer holding `bytes`, flipped and ready to drain. Empty input still gets one byte of storage. */
  def of(bytes: Array[Byte])(using Zone): ByteBuffer = {
    val buf = allocate(math.max(bytes.length, 1))
    buf.put(bytes)
    buf.flip()
    buf
  }

  /** Runs `body` with a kernel-addressable `ByteBuffer` representing `buf`: passes `buf` directly if it is already
    * pointer-backed (`allocate` / `PointerBuffer.wrap`), or stages it through a temporary native buffer (copying
    * remaining bytes in if `copyIn`, and copying written bytes back and advancing `buf`'s position if `copyOut`).
    */
  inline def staged[A](buf: ByteBuffer, inline copyIn: Boolean, inline copyOut: Boolean)(
      inline body: ByteBuffer => A
  ): A =
    if buf.hasPointer() then body(buf)
    else {
      val zone = Zone.open()
      try {
        val stand = standIn(buf, stagingMemory(buf.remaining())(using zone), copyIn)
        val result = body(stand)
        settle(buf, stand, copyOut)
        result
      } finally zone.close()
    }

  /** Like `staged` for an array of buffers: pointer-backed buffers are passed directly and heap/read-only buffers are
    * staged through temporary native buffers.
    */
  inline def staged[A](bufs: Array[ByteBuffer], inline copyIn: Boolean, inline copyOut: Boolean)(
      inline body: Array[ByteBuffer] => A
  ): A =
    if bufs.forall(_.hasPointer()) then body(bufs)
    else {
      val stands = bufs.clone()
      val zone = Zone.open() // the stand-ins' memory, all of it freed as the op is done
      try {
        for i <- bufs.indices if !bufs(i).hasPointer() do
          stands(i) = standIn(bufs(i), stagingMemory(bufs(i).remaining())(using zone), copyIn)
        val result = body(stands)
        for i <- bufs.indices if stands(i) ne bufs(i) do settle(bufs(i), stands(i), copyOut)
        result
      } finally zone.close()
    }

  /** Allocates `max(size, 1)` bytes in `zone` for a staging buffer. */
  def stagingMemory(size: Int)(using zone: Zone): Ptr[Byte] = alloc[Byte](math.max(size, 1))

  /** Wraps `memory` as a staging buffer sized to `buf.remaining()`, copying `buf`'s remaining bytes in if `copyIn`. */
  def standIn(buf: ByteBuffer, memory: Ptr[Byte], copyIn: Boolean): ByteBuffer = {
    val size = buf.remaining()
    val stand = PointerBuffer.wrap(memory, math.max(size, 1))
    stand.limit(size)
    if copyIn then {
      stand.put(buf.duplicate())
      stand.position(0)
    }
    stand
  }

  /** Syncs progress from staging buffer `stand` back to `buf`: copies written bytes back if `copyOut`, and advances
    * `buf`'s position by the amount moved.
    */
  def settle(buf: ByteBuffer, stand: ByteBuffer, copyOut: Boolean): Unit = {
    val moved = stand.position()
    if copyOut then {
      val got = stand.duplicate()
      got.flip()
      buf.put(got)
    } else buf.position(buf.position() + moved)
  }

  /** The address of the buffer's first byte. */
  def pointer(buf: ByteBuffer): Ptr[Byte] =
    buf.pointer()

  /** The address of the buffer's current position. */
  def atPosition(buf: ByteBuffer): Ptr[Byte] = buf.pointer() + buf.position()

  /** Moves the position forward after the kernel filled or drained `n` bytes at it. */
  def advance(buf: ByteBuffer, n: Int): Unit = buf.position(buf.position() + n)
}
