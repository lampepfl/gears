package gears.async.io
package testkit

import gears.io.testkit.Allocator

import java.nio.ByteBuffer

/** opens an Arena that can allocate an IO backends preferred kind of ByteBuffer */
private[testkit] object PlatformArena extends Allocator {
  // Scala.js's arenas: direct buffers, which the garbage collector frees once unused, so closing frees nothing.
  def open(): BufferArena = new BufferArena {
    def allocate(capacity: Int): ByteBuffer = {
      require(capacity > 0, "Buffer capacity must be positive")
      ByteBuffer.allocateDirect(capacity)
    }

    def close(): Unit = ()
  }
}
