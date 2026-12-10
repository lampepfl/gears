package gears.async.io.node.host

import java.io.IOException
import java.nio.ByteBuffer
import scala.scalajs.js
import scala.scalajs.js.typedarray.TypedArrayBufferOps.*
import scala.scalajs.js.typedarray.Uint8Array

/** Non-blocking `ByteSource` and `ByteSink` wrapper around a Node `net.Socket`.
  *
  * Reads use flowing mode with backpressure: incoming `"data"` chunks are handed to a waiting reader or buffered while
  * calling `socket.pause()` (so Node buffers up to its high-water mark and then stops reading from the OS, preserving
  * TCP flow control); draining the buffered chunk calls `socket.resume()`.
  *
  * Writes submit at most `ChunkSize` bytes at a time and block further writes while `socket.writableLength > 0` so
  * Node never buffers unboundedly and a waiting write cancelled before flush has written nothing.
  *
  * Event listeners are attached once for the lifetime of the stream so waiting operations allocate no Node listeners.
  */
private[node] final class NodeStream(socket: js.Dynamic, readable: Boolean, writable: Boolean)
    extends ByteSource
    with ByteSink {
  private var endSeen = false
  private var error: IOException | Null = null
  private var closed = false
  private var flushWatched = false
  private var shutDown = !writable

  private def tellReader(): Unit = {
    val tell = onReadable
    if tell != null then tell()
  }

  private def tellWriter(): Unit = {
    val tell = onWritable
    if tell != null then tell()
  }

  // The chunks handed over that no read has taken: the first, from `firstAt`, and any that came behind it.
  private var first: Uint8Array | Null = null
  private var firstAt = 0
  private var firstLength = 0
  private val behind = scala.collection.mutable.ArrayDeque.empty[Uint8Array]
  private var paused = false

  private val dataSeen: js.Function1[Uint8Array, Unit] = chunk => {
    if first == null then {
      first = chunk
      firstAt = 0
      firstLength = chunk.length
    } else behind.append(chunk)
    tellReader()
    // Whatever a waiting read did not take is kept, and Node hands over no more until it is taken.
    if first != null && !paused then {
      paused = true
      socket.pause(): Unit
    }
  }

  /** Advances past `count` consumed bytes in the head buffered chunk, resuming `socket` once all buffered chunks
    * drain.
    */
  private def taken(count: Int): Unit = {
    firstAt += count
    if firstAt == firstLength then
      if behind.isEmpty then {
        first = null
        if paused then {
          paused = false
          if !closed then socket.resume(): Unit
        }
      } else {
        val next = behind.removeHead()
        first = next
        firstAt = 0
        firstLength = next.length
      }
  }
  private val endOfStream: js.Function0[Unit] = () => {
    endSeen = true
    tellReader()
  }
  private val failed: js.Function1[js.Dynamic, Unit] = failure => {
    if error == null then error = NodeErr.io(failure)
    tellReader()
    tellWriter()
  }
  private val closedSeen: js.Function0[Unit] = () => {
    closed = true
    tellReader()
    tellWriter()
  }

  /** Callback fired once Node finishes flushing previously buffered write data to the OS, waking any waiting writer.
    * Writes flushed immediately to the OS do not register a callback.
    */
  private val flushed: js.Function1[js.Dynamic, Unit] = failure => {
    flushWatched = false
    if NodeErr.failed(failure) && error == null then error = NodeErr.io(failure)
    tellWriter()
  }

  /** Bytes currently buffered inside Node's `net.Socket` awaiting flush to the OS. */
  private def unsent: Int = socket.writableLength.asInstanceOf[Int]

  socket.on("error", failed)
  socket.on("close", closedSeen)
  if readable then {
    socket.on("end", endOfStream)
    socket.on("data", dataSeen)
  }

  // What Node handed over is read whether or not the socket has closed since: Node closes one of itself once both
  // ends have ended, at the peer's end if ours came first, and the last of what the peer sent may be held here then.
  def read(max: Int): Uint8Array | Null = {
    val chunk = first
    if chunk != null then {
      val count = math.min(max, firstLength - firstAt)
      val part = if count == firstLength then chunk else chunk.subarray(firstAt, firstAt + count)
      taken(count)
      part
    } else if error != null then throw error.nn
    else if endSeen || closed then ByteSource.Ended
    else null
  }

  override def readInto(buf: ByteBuffer): Int = {
    val chunk = first
    if chunk != null then {
      val position = buf.position()
      val count = math.min(buf.remaining(), firstLength - firstAt)
      NodeGlue.copyIn(chunk, firstAt, count, buf.arrayBuffer(), buf.arrayBufferOffset() + position)
      buf.position(position + count)
      taken(count)
      count
    } else if error != null then throw error.nn
    else if endSeen || closed then ByteSource.AtEnd
    else ByteSource.NoneYet
  }

  /** Returns `ByteSink.Blocked` when Node still holds buffered bytes, attaching `flushed` via a zero-length write so
    * the writer is notified once prior bytes flush.
    */
  private def blocked(): Int = {
    if !flushWatched then {
      flushWatched = true
      try socket.write(NodeStream.Nothing, flushed): Unit
      catch {
        case js.JavaScriptException(failure) =>
          flushWatched = false
          if error == null then error = NodeErr.io(failure)
          throw error.nn
      }
    }
    ByteSink.Blocked
  }

  def write(bufs: Array[ByteBuffer]): Int = {
    if shutDown then throw new IOException("The stream is shut down for writing")
    if error != null then throw error.nn
    if closed then throw new IOException("Broken pipe: the stream has closed")
    if bufs.length == 1 && bufs(0).hasArrayBuffer() then {
      // One buffer whose memory JavaScript has: asked, copied and written in one call.
      val buf = bufs(0)
      val position = buf.position()
      val count = math.min(NodeStream.ChunkSize, buf.remaining())
      val written =
        try NodeGlue.putFrom(socket, buf.arrayBuffer(), buf.arrayBufferOffset() + position, count)
        catch {
          case js.JavaScriptException(failure) => // refused outright
            if error == null then error = NodeErr.io(failure)
            throw error.nn
        }
      if written < 0 then blocked()
      else {
        buf.position(position + count)
        count
      }
    } else if unsent > 0 then blocked()
    else {
      val chunk = NodeBuffer.drain(bufs, math.min(NodeStream.ChunkSize, NodeBuffer.room(bufs)))
      try NodeGlue.put(socket, chunk)
      catch {
        case js.JavaScriptException(failure) => // refused outright
          if error == null then error = NodeErr.io(failure)
          throw error.nn
      }
      chunk.length
    }
  }

  /** Half-closes the write side (`socket.end()`) after any previously written bytes. */
  def shutdown(): Unit =
    if !shutDown then {
      shutDown = true
      if !closed then socket.end(): Unit
    }

  /** Closes the stream; any bytes still buffered in Node are flushed afterward (matching OS socket close behavior). */
  def close(done: () => Unit): Boolean = {
    first = null
    behind.clear()
    if !closed then
      if unsent > 0 && error == null then socket.destroySoon(): Unit
      else socket.destroy(): Unit
    true
  }
}

private[node] object NodeStream {

  /** Maximum bytes handed to Node in a single `socket.write` call. */
  inline val ChunkSize = 65536

  val ignore: js.Function1[js.Dynamic, Unit] = _ => ()

  private val Nothing = new Uint8Array(0)
}
