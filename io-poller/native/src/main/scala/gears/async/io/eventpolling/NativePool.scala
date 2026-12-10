package gears.async.io.eventpolling

import gears.async.io.posix.NativeBuffer
import gears.async.io.shareable.LendingPool

import java.nio.ByteBuffer
import scala.scalanative.unsafe.Zone

/** Buffer pool backed by native memory allocated in a `Zone` so reads require no copy; the zone is freed when the pool
  * closes.
  */
final class NativePool(bufferSize: Int, buffers: Int) extends LendingPool(bufferSize, buffers) {
  private val zone = Zone.open()

  protected def allocate(): ByteBuffer = NativeBuffer.allocate(bufferSize)(using zone)

  protected def free(): Unit = zone.close()
}
