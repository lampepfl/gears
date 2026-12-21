package gears.async.io
package posix

import java.nio.ByteBuffer
import scala.scalanative.memory.PointerBuffer
import scala.scalanative.memory.PointerBufferOps.given
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Pointer-backed `ByteBuffer` helpers over Scala Native `Zone` memory. Because `ByteBuffer.allocateDirect` is
  * heap-backed on Scala Native, `PointerBuffer.wrap` is used to obtain kernel-addressable buffers tied to a `Zone`'s
  * lifetime.
  */
private[io] object NativeBuffer {

  /** Allocates a zero-initialized, pointer-backed `ByteBuffer` of `capacity` bytes in `zone`. */
  def allocate(capacity: Int)(using Zone): ByteBuffer = {
    require(capacity > 0, "Buffer capacity must be positive")
    PointerBuffer.wrap(alloc[Byte](capacity), capacity)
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

  /** Like `staged` for an array of buffers: pointer-backed buffers and already-empty buffers (`!hasRemaining()`) are
    * passed directly, while non-empty heap/read-only buffers are staged through temporary native buffers.
    */
  inline def staged[A](bufs: Array[ByteBuffer], inline copyIn: Boolean, inline copyOut: Boolean)(
      inline body: Array[ByteBuffer] => A
  ): A =
    if allAddressable(bufs) then body(bufs)
    else {
      val stands = bufs.clone()
      val zone = Zone.open() // the stand-ins' memory, all of it freed as the op is done
      try {
        var i = 0
        while i < bufs.length do {
          val b = bufs(i)
          if b.hasRemaining() && !b.hasPointer() then
            stands(i) = standIn(b, stagingMemory(b.remaining())(using zone), copyIn)
          i += 1
        }
        val result = body(stands)
        i = 0
        while i < bufs.length do {
          if stands(i) ne bufs(i) then settle(bufs(i), stands(i), copyOut)
          i += 1
        }
        result
      } finally zone.close()
    }

  /** Returns `true` if every non-empty buffer in `bufs` is already pointer-backed. */
  def allAddressable(bufs: Array[ByteBuffer]): Boolean = {
    var i = 0
    while i < bufs.length do {
      val b = bufs(i)
      if b.hasRemaining() && !b.hasPointer() then return false
      i += 1
    }
    true
  }

  /** Allocates `max(size, 1)` uninitialized bytes in `zone` for a temporary staging buffer. */
  def stagingMemory(size: Int)(using zone: Zone): Ptr[Byte] = zone.alloc(math.max(size, 1).toCSize)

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

  /** Syncs progress from staging buffer `stand` back to `buf`: if `stand` advanced, copies written bytes back when
    * `copyOut` is `true` and advances `buf`'s position by the amount moved.
    */
  def settle(buf: ByteBuffer, stand: ByteBuffer, copyOut: Boolean): Unit = {
    val moved = stand.position()
    if moved > 0 then
      if copyOut then {
        val got = stand.duplicate()
        got.flip()
        buf.put(got)
      } else buf.position(buf.position() + moved)
  }

  /** The address of the buffer's current position. */
  def atPosition(buf: ByteBuffer): Ptr[Byte] = buf.pointer() + buf.position()

  /** Moves the position forward after the kernel filled or drained `n` bytes at it. */
  def advance(buf: ByteBuffer, n: Int): Unit = buf.position(buf.position() + n)
}
