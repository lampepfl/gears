package gears.async.io
package node

import gears.async.io.node.host.NodeBuffer

import java.io.IOException
import java.nio.ByteBuffer
import scala.scalajs.js.typedarray.Uint8Array

/** Buffer pool for the Node.js backend. Rather than allocating memory, pooled reads wrap Node's own stream chunks (at
  * most `bufferSize` bytes each) directly without copying; the pool enforces the `buffers` limit on concurrently held
  * chunks to bound backpressure.
  */
private[node] final class NodePool(val bufferSize: Int, val buffers: Int) extends BufferPool {
  require(bufferSize > 0 && buffers > 0, s"A pool has buffers of some size: $buffers of $bufferSize bytes")
  private var held = 0
  private var closed = false

  def available: Int = buffers - held

  /** Throws `IOException` if the pool is closed or at capacity. Called before pulling bytes from a stream so a rejected
    * read consumes no data (safe without locking on Node's single thread).
    */
  private[node] def checkFree(): Unit = {
    if closed then throw new IOException("The pool is closed")
    if held == buffers then throw new IOException(s"The pool has no buffer free: all $buffers are held")
  }

  /** Acquires a slot and wraps `chunk` (or an empty view at EOF when `null`) as a `Received` held until released. */
  private[node] def received(chunk: Uint8Array | Null): Received = {
    checkFree()
    val bytes: ByteBuffer = if chunk == null then ByteBuffer.allocate(0) else NodeBuffer.wrap(chunk)
    held += 1
    new Received {
      private var released = false
      def buffer: ByteBuffer = bytes
      def release(): Unit = {
        if released then throw new IllegalStateException("Released already")
        released = true
        held -= 1
      }
    }
  }

  def close(): Unit =
    if !closed then {
      if held > 0 then throw new IllegalArgumentException(s"$held of the pool's buffers are still held")
      closed = true
    }
}
