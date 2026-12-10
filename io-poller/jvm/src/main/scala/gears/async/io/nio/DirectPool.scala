package gears.async.io.nio

import gears.async.io.shareable.LendingPool

import java.nio.ByteBuffer

/** Pool of direct `ByteBuffer`s that JDK channels can read into without copying; backing memory is freed by the GC. */
final class DirectPool(bufferSize: Int, buffers: Int) extends LendingPool(bufferSize, buffers) {
  protected def allocate(): ByteBuffer = ByteBuffer.allocateDirect(bufferSize)

  protected def free(): Unit = ()
}
