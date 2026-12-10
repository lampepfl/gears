package gears.async.io.shareable

import gears.async.io.BufferPool
import gears.async.io.Received

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Buffer pool that lends pre-allocated buffers one at a time from a free list to pooled reads and, via `Received`, to
  * their callers. Subclasses manage the backing memory by implementing `allocate` (called once per buffer) and `free`
  * (called when the pool closes).
  */
abstract class LendingPool(val bufferSize: Int, val buffers: Int) extends BufferPool {
  require(bufferSize > 0 && buffers > 0, s"A pool has buffers of some size: $buffers of $bufferSize bytes")

  /** Allocates a buffer of `bufferSize` bytes addressable by the OS/kernel. */
  protected def allocate(): ByteBuffer

  /** Releases all backing memory allocated by `allocate`. */
  protected def free(): Unit

  /** Free list of available buffers, guarded by this pool's monitor (along with `closed`). Populated lazily on first
    * use so subclass initialization finishes before `allocate` is called.
    */
  private var freeList: Array[ByteBuffer] | Null = null
  private var freeCount = buffers
  private var closed = false

  final def available: Int = synchronized(if closed then 0 else freeCount)

  /** Leases a cleared buffer from the pool, throwing `IOException` if the pool is closed or exhausted. */
  final def take(): ByteBuffer = synchronized {
    if closed then throw new IOException("The pool is closed")
    if freeCount == 0 then throw new IOException(s"The pool has no buffer free: all $buffers are held")
    var list = freeList
    if list == null then
      list = Array.fill(buffers)(allocate())
      freeList = list
    freeCount -= 1
    val buffer = list(freeCount)
    buffer.clear()
    buffer
  }

  /** Returns a leased buffer (not wrapped in a `Received`) back to the free list. */
  final def give(buffer: ByteBuffer): Unit = synchronized {
    freeList.nn(freeCount) = buffer
    freeCount += 1
  }

  /** Wraps a leased, `filled` buffer as a `Received` that returns the buffer to the pool when released. */
  final def received(filled: ByteBuffer): Received = new Received {
    private val released = new AtomicBoolean()
    def buffer: ByteBuffer = filled
    def release(): Unit = {
      if !released.compareAndSet(false, true) then throw new IllegalStateException("Released already")
      give(filled)
    }
  }

  final def close(): Unit = synchronized {
    if !closed then
      if freeCount < buffers then
        throw new IllegalArgumentException(s"${buffers - freeCount} of the pool's buffers are still held")
      closed = true
      freeList = null
      free()
  }
}
