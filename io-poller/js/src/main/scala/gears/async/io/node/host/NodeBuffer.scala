package gears.async.io.node.host

import java.nio.ByteBuffer
import scala.scalajs.js
import scala.scalajs.js.typedarray.Int8Array
import scala.scalajs.js.typedarray.TypedArrayBuffer
import scala.scalajs.js.typedarray.TypedArrayBufferOps.*
import scala.scalajs.js.typedarray.Uint8Array
import scala.scalajs.js.typedarray.byteArray2Int8Array

/** Transfers bytes between Java `ByteBuffer`s and Node `Uint8Array` chunks. Because Node retains submitted chunks until
  * transmitted and returns its own chunks on reads, bytes are copied across the boundary: direct buffers backed by a JS
  * `ArrayBuffer` take a single block copy, while heap or read-only buffers require an extra copy.
  */
private[node] object NodeBuffer {

  // A buffer on the heap is an array of WebAssembly's, which JavaScript cannot reach, and an array converted to one of
  // JavaScript's goes a byte at a call across. Its bytes go 32 at a call instead, as eight words, the first byte of
  // each its lowest: poured into a chunk by JavaScript (`NodeGlue.pour`), or handed here by JavaScript, word by word,
  // as it spills a chunk (`NodeGlue.spill`).

  /** Packs up to four bytes (`count`) starting at `bytes(at)` into a little-endian 32-bit word. */
  private inline def word(bytes: Array[Byte], at: Int, count: Int): Int =
    if count == 4 then
      (bytes(at) & 0xff) | ((bytes(at + 1) & 0xff) << 8) | ((bytes(at + 2) & 0xff) << 16) | (bytes(at + 3) << 24)
    else {
      var value = 0
      var i = count - 1
      while i >= 0 do {
        value = (value << 8) | (bytes(at + i) & 0xff)
        i -= 1
      }
      value
    }

  // Where a chunk being spilled goes: one array at a time, on one thread.
  private var spillInto: Array[Byte] | Null = null
  private var spillAt = 0
  private var spillLeft = 0

  private def unpack(into: Array[Byte], at: Int, word: Int, count: Int): Unit =
    if count >= 4 then {
      into(at) = word.toByte
      into(at + 1) = (word >>> 8).toByte
      into(at + 2) = (word >>> 16).toByte
      into(at + 3) = (word >>> 24).toByte
    } else {
      var i = 0
      while i < count do {
        into(at + i) = (word >>> (i * 8)).toByte
        i += 1
      }
    }

  /** Callback receiving up to 32 bytes (as eight little-endian 32-bit words) from `NodeGlue.spill`. */
  private val spilled: js.Function8[Int, Int, Int, Int, Int, Int, Int, Int, Unit] = (a, b, c, d, e, f, g, h) => {
    val into = spillInto.nn
    val at = spillAt
    val left = spillLeft
    unpack(into, at, a, left)
    if left > 4 then unpack(into, at + 4, b, left - 4)
    if left > 8 then unpack(into, at + 8, c, left - 8)
    if left > 12 then unpack(into, at + 12, d, left - 12)
    if left > 16 then unpack(into, at + 16, e, left - 16)
    if left > 20 then unpack(into, at + 20, f, left - 20)
    if left > 24 then unpack(into, at + 24, g, left - 24)
    if left > 28 then unpack(into, at + 28, h, left - 28)
    spillAt = at + 32
    spillLeft = left - 32
  }

  /** Returns the total number of remaining bytes across `bufs`. */
  def remaining(bufs: Array[ByteBuffer]): Long = {
    var total = 0L
    var i = 0
    while i < bufs.length do {
      total += bufs(i).remaining()
      i += 1
    }
    total
  }

  /** Returns `remaining(bufs)` clamped to `Int.MaxValue`. */
  def room(bufs: Array[ByteBuffer]): Int = math.min(remaining(bufs), Int.MaxValue.toLong).toInt

  /** Wraps `chunk` zero-copy as a `ByteBuffer` positioned at `0` with limit `chunk.length`. */
  def wrap(chunk: Uint8Array): ByteBuffer = TypedArrayBuffer.wrap(chunk.buffer, chunk.byteOffset, chunk.length)

  /** Views `chunk` as a signed `Int8Array` for bulk conversion to/from WebAssembly `Array[Byte]`. */
  private def signed(chunk: Uint8Array): Int8Array = new Int8Array(chunk.buffer, chunk.byteOffset, chunk.length)

  /** Copies `count` bytes from `chunk` (starting at `from`) into `buf` and advances its position. Direct
    * `ArrayBuffer`-backed buffers copy directly in one block; heap buffers copy via a bulk Wasm/JS array transfer;
    * other buffers fall back to byte-by-byte copying.
    */
  private def put(buf: ByteBuffer, chunk: Uint8Array, from: Int, count: Int): Unit =
    if buf.hasArrayBuffer() then {
      val position = buf.position()
      NodeGlue.copyIn(chunk, from, count, buf.arrayBuffer(), buf.arrayBufferOffset() + position)
      buf.position(position + count)
    } else if buf.hasArray() then {
      spillInto = buf.array()
      spillAt = buf.arrayOffset() + buf.position()
      spillLeft = count
      NodeGlue.spill(chunk, from, count, spilled)
      spillInto = null
      buf.position(buf.position() + count)
    } else buf.put(wrap(chunk.subarray(from, from + count))): Unit

  /** Copies `count` bytes from `buf` (advancing its position) into `chunk` starting at `at`, mirroring `put`. Read-only
    * buffers do not expose their backing array and are copied via an intermediate array.
    */
  private def get(buf: ByteBuffer, chunk: Uint8Array, at: Int, count: Int): Unit =
    if buf.hasArrayBuffer() then {
      val position = buf.position()
      NodeGlue.copyOut(buf.arrayBuffer(), buf.arrayBufferOffset() + position, count, chunk, at)
      buf.position(position + count)
    } else if buf.hasArray() then {
      val bytes = buf.array()
      val start = buf.arrayOffset() + buf.position()
      var i = 0
      while count - i >= 32 do {
        val o = start + i
        NodeGlue.pour(
          chunk,
          at + i,
          32,
          word(bytes, o, 4),
          word(bytes, o + 4, 4),
          word(bytes, o + 8, 4),
          word(bytes, o + 12, 4),
          word(bytes, o + 16, 4),
          word(bytes, o + 20, 4),
          word(bytes, o + 24, 4),
          word(bytes, o + 28, 4)
        )
        i += 32
      }
      if i < count then {
        val o = start + i
        val left = count - i
        def part(n: Int): Int = if left > n * 4 then word(bytes, o + n * 4, math.min(4, left - n * 4)) else 0
        NodeGlue.pour(chunk, at + i, left, part(0), part(1), part(2), part(3), part(4), part(5), part(6), part(7))
      }
      buf.position(buf.position() + count)
    } else {
      // Read-only, on the heap: its array is hidden, so it is copied out first.
      val bytes = new Array[Byte](count)
      buf.get(bytes)
      signed(chunk).set(byteArray2Int8Array(bytes), at)
    }

  /** Copies `count` bytes from the start of `chunk` into `buf` (caller ensures `buf` has room). */
  def fillFrom(buf: ByteBuffer, chunk: Uint8Array, count: Int): Unit = if count > 0 then put(buf, chunk, 0, count)

  /** Copies `chunk` into `bufs` in order, filling each to its limit before advancing (caller ensures sufficient
    * room).
    */
  def fill(bufs: Array[ByteBuffer], chunk: Uint8Array): Unit = {
    var from = 0
    var i = 0
    while from < chunk.length do {
      val buf = bufs(i)
      val count = math.min(buf.remaining(), chunk.length - from)
      if count > 0 then {
        put(buf, chunk, from, count)
        from += count
      }
      i += 1
    }
  }

  /** Drains `n` bytes from `bufs` in order (advancing positions) into a freshly allocated `Uint8Array` for Node. */
  def drain(bufs: Array[ByteBuffer], n: Int): Uint8Array = {
    val chunk = NodeGlue.allocate(n)
    var at = 0
    var i = 0
    while at < n do {
      val buf = bufs(i)
      val count = math.min(buf.remaining(), n - at)
      if count > 0 then {
        get(buf, chunk, at, count)
        at += count
      }
      i += 1
    }
    chunk
  }

  /** Copies the first `n` bytes of `bufs` in order into a freshly allocated `Uint8Array` without advancing
    * positions.
    */
  def copy(bufs: Array[ByteBuffer], n: Int): Uint8Array = {
    val chunk = NodeGlue.allocate(n)
    var at = 0
    var i = 0
    while at < n do {
      val buf = bufs(i)
      val count = math.min(buf.remaining(), n - at)
      if count > 0 then {
        if buf.hasArrayBuffer() then
          NodeGlue.copyOut(buf.arrayBuffer(), buf.arrayBufferOffset() + buf.position(), count, chunk, at)
        else get(buf.duplicate(), chunk, at, count)
        at += count
      }
      i += 1
    }
    chunk
  }

  /** Advances the positions of `bufs` in order by a total of `n` bytes. */
  def skip(bufs: Array[ByteBuffer], n: Int): Unit = {
    var left = n
    var i = 0
    while left > 0 do {
      val buf = bufs(i)
      val step = math.min(buf.remaining(), left)
      buf.position(buf.position() + step)
      left -= step
      i += 1
    }
  }
}
