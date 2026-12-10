package gears.async.io
package testkit

import gears.io.testkit.Allocator

import java.nio.ByteBuffer
import scala.scalanative.memory.PointerBuffer
import scala.scalanative.unsafe.*

/** opens an Arena that can allocate an IO backends preferred kind of ByteBuffer */
private[testkit] object PlatformArena extends Allocator {
  // Opens a `Zone`, which will allocate off-heap native pointers for the lifetime of the arena,
  // accessed through `PointerBuffer` (`ByteBuffer.allocateDirect` is heap-backed on Scala Native).
  // Zone is not thread-safe, so allocations/close are synchronized.

  def open(): BufferArena = new BufferArena {
    private val zone = Zone.open()

    def allocate(capacity: Int): ByteBuffer = {
      require(capacity > 0, "Buffer capacity must be positive")
      synchronized(PointerBuffer.wrap(alloc[Byte](capacity)(using zone), capacity))
    }

    def close(): Unit = synchronized(zone.close())
  }
}
