package gears.async.io.bench

import java.nio.ByteBuffer

/** JVM buffer helpers for benchmarks using direct `ByteBuffer`s for zero-copy channel I/O. */
object BenchPlatform {
  def buffer(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size)

  /** Allocates a buffer for array-based access (direct on JVM, since bulk array copies are fast either way). */
  def arrayBuffer(size: Int): ByteBuffer = buffer(size)
}
