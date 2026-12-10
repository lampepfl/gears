package gears.async.io.node.host

import java.nio.ByteBuffer
import scala.scalajs.js.typedarray.Uint8Array

/** Non-blocking byte source over Node I/O where would-block and EOF are returned as values rather than exceptions.
  * Notifies its owning handle via the single `onReadable` callback when readability changes.
  */
trait ByteSource {

  /** Reads up to `max` available bytes as a `Uint8Array`, returning `ByteSource.Ended` at EOF or `null` if reading
    * would block. Throws `IOException` if the stream has failed.
    */
  def read(max: Int): Uint8Array | Null

  /** Reads directly into a JS-accessible `ByteBuffer` (`hasArrayBuffer`), advancing its position. Returns bytes read,
    * `ByteSource.NoneYet` if reading would block, or `ByteSource.AtEnd` at EOF.
    */
  def readInto(buf: ByteBuffer): Int = {
    val chunk = read(buf.remaining())
    if chunk == null then ByteSource.NoneYet
    else if chunk eq ByteSource.Ended then ByteSource.AtEnd
    else {
      NodeBuffer.fillFrom(buf, chunk, chunk.length)
      chunk.length
    }
  }

  /** Callback set by the owning handle, invoked when data, EOF, or an error becomes available. */
  var onReadable: (() => Unit) | Null = null

  /** Notifies the source when a reader starts (`on = true`) or stops (`on = false`) waiting (used by polling
    * sources).
    */
  def listening(on: Boolean): Unit = ()

  /** Closes this source. Returns `true` if closed synchronously, or `false` if `done` will be invoked
    * asynchronously.
    */
  def close(done: () => Unit): Boolean
}

object ByteSource {

  /** Sentinel returned by `read` at end-of-stream. */
  val Ended: Uint8Array = new Uint8Array(0)

  /** Sentinels returned by `readInto` for would-block (`NoneYet`) and end-of-stream (`AtEnd`). */
  inline val NoneYet = 0
  inline val AtEnd = -1
}

/** Non-blocking byte sink over Node I/O. */
trait ByteSink {

  /** Writes at least one byte from `bufs` in order (advancing positions), returning bytes written or `ByteSink.Blocked`
    * (without consuming any bytes) if writing would block. Throws `IOException` on write error.
    */
  def write(bufs: Array[ByteBuffer]): Int

  /** Callback set by the owning handle, invoked when the sink becomes writable again or fails. */
  var onWritable: (() => Unit) | Null = null

  /** Closes this sink. Returns `true` if closed synchronously, or `false` if `done` will be invoked asynchronously. */
  def close(done: () => Unit): Boolean
}

object ByteSink {
  inline val Blocked = -1
}
