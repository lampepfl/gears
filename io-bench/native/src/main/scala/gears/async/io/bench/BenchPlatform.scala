package gears.async.io.bench

import java.nio.ByteBuffer
import scala.scalanative.memory.PointerBuffer
import scala.scalanative.unsafe.*

/** Scala Native buffer helpers for benchmarks using process-lived native `Zone` memory. */
object BenchPlatform {
  private val zone = Zone.open()

  def buffer(size: Int): ByteBuffer = zone.synchronized(PointerBuffer.wrap(alloc[Byte](size)(using zone), size))

  /** Allocates a native-memory buffer for array-based access. */
  def arrayBuffer(size: Int): ByteBuffer = buffer(size)
}
