package gears.async.io
package node

import gears.async.io.node.host.ByteSink
import gears.async.io.node.host.ByteSource
import gears.async.io.node.host.NodeBuffer

import java.io.IOException
import java.nio.ByteBuffer
import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array

/** Bounded in-memory stream (`Capacity` bytes) used as a test fixture for the Node.js backend, which does not implement
  * `Pipes`. Exercises the backend's stream operations, waiting, and wake-ups without OS socket involvement.
  */
private[node] final class MemoryStream extends ByteSource with ByteSink {
  private val chunks = js.Array[Uint8Array]()
  private var held = 0
  private var writerGone = false
  private var readerGone = false

  private def tell(listener: (() => Unit) | Null): Unit = if listener != null then listener()

  def read(max: Int): Uint8Array | Null =
    if held == 0 then if writerGone then ByteSource.Ended else null
    else {
      val first = chunks(0)
      val taken =
        if first.length <= max then {
          chunks.shift()
          first
        } else {
          chunks(0) = first.subarray(max)
          first.subarray(0, max)
        }
      held -= taken.length
      tell(onWritable)
      taken
    }

  def write(bufs: Array[ByteBuffer]): Int =
    if readerGone then throw new IOException("Broken pipe: its read end is closed")
    else if held == MemoryStream.Capacity then ByteSink.Blocked
    else {
      val chunk = NodeBuffer.drain(bufs, math.min(MemoryStream.Capacity - held, NodeBuffer.room(bufs)))
      chunks.push(chunk)
      held += chunk.length
      tell(onReadable)
      chunk.length
    }

  def close(done: () => Unit): Boolean = true

  /** Marks the read end closed, discarding buffered chunks and failing subsequent writes. */
  def closeReader(): Unit = {
    readerGone = true
    chunks.length = 0
    held = 0
    tell(onWritable)
  }

  /** Marks the write end closed so readers observe EOF after draining buffered chunks. */
  def closeWriter(): Unit = {
    writerGone = true
    tell(onReadable)
  }
}

private[node] object MemoryStream {
  inline val Capacity = 65536
}

/** Wrapper exposing either the read side (`ByteSource`) or write side (`ByteSink`) of a `MemoryStream`. */
private final class MemorySide(stream: MemoryStream, reads: Boolean) extends ByteSource with ByteSink {
  def read(max: Int): Uint8Array | Null = stream.read(max)
  def write(bufs: Array[ByteBuffer]): Int = stream.write(bufs)

  def close(done: () => Unit): Boolean = {
    if reads then stream.closeReader() else stream.closeWriter()
    true
  }
}

/** `StreamFixture` backed by in-memory `MemoryStream` pairs for Node.js backend tests. */
trait MemoryStreamFixture extends gears.async.io.testkit.StreamFixture {
  val backend: NodeBackend.type

  protected def stream(
      io: Io[backend.Interface]
  )(using gears.async.Async.Spawn): (io.ops.Readable, io.ops.Writable) = {
    val memory = new MemoryStream
    val reads = new MemorySide(memory, reads = true)
    val writes = new MemorySide(memory, reads = false)
    val owner = io.asInstanceOf[NodeRun].owner
    val in = new ReadEnd("memory stream's read end", owner, reads)
    val out = new WriteEnd("memory stream's write end", owner, writes)
    // The handles gave each side its listener; the stream tells through them.
    memory.onReadable = () => { val tell = reads.onReadable; if tell != null then tell() }
    memory.onWritable = () => { val tell = writes.onWritable; if tell != null then tell() }
    (in, out)
  }
}
