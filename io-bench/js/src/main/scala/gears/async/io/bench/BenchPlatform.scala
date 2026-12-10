package gears.async.io.bench

import java.nio.ByteBuffer

/** Scala.js buffer helpers for benchmarks: direct buffers backed by JS typed arrays. */
object BenchPlatform {
  def buffer(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size)

  /** Allocates a heap `ByteBuffer` for array-based access (bulk copy within Wasm rather than byte-by-byte JS calls). */
  def arrayBuffer(size: Int): ByteBuffer = ByteBuffer.allocate(size)
}
