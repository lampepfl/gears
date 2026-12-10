package gears.async.io.node.host

import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport
import scala.scalajs.js.typedarray.ArrayBuffer
import scala.scalajs.js.typedarray.Uint8Array

/** Inline JavaScript source for `NodeGlue` encoded as a `data:` URL so no external `.mjs` file needs to be bundled.
  * Must not contain `?`, `#`, or `%` characters (which are URL-special in unencoded `data:` URLs).
  */
private[node] object NodeGlueModule {
  final val Address =
    "data:text/javascript," +
      // putFrom
      "export function putFrom(socket, memory, offset, count) { if (socket.writableLength > 0) return -1;" +
      " const chunk = Buffer.allocUnsafe(count); chunk.set(new Uint8Array(memory, offset, count));" +
      " socket.write(chunk); return count; }" +
      // sendFrom
      " export function sendFrom(socket, memory, offset, count, port, host, sent) {" +
      " const packet = Buffer.allocUnsafe(count); packet.set(new Uint8Array(memory, offset, count));" +
      " if (host === undefined) socket.send(packet, sent); else socket.send(packet, port, host, sent); }" +
      // put
      " export function put(socket, chunk) { socket.write(chunk); }" +
      // copyIn
      " export function copyIn(chunk, from, count, memory, offset) {" +
      " let source = chunk; if (from !== 0 || count !== chunk.length) source = chunk.subarray(from, from + count);" +
      " new Uint8Array(memory, offset, count).set(source); }" +
      // copyOut
      " export function copyOut(memory, offset, count, chunk, at) {" +
      " chunk.set(new Uint8Array(memory, offset, count), at); }" +
      // pour, spill: bytes 32 at a call, as eight words whose first byte is the lowest, whichever way this machine
      // keeps a word: every word is read and written through a `DataView`, told so
      " const scratch = new ArrayBuffer(32); const words = new DataView(scratch); const wordBytes = new Uint8Array(scratch);" +
      " export function pour(chunk, at, count, a, b, c, d, e, f, g, h) {" +
      " words.setInt32(0, a, true); words.setInt32(4, b, true); words.setInt32(8, c, true); words.setInt32(12, d, true);" +
      " words.setInt32(16, e, true); words.setInt32(20, f, true); words.setInt32(24, g, true); words.setInt32(28, h, true);" +
      " if (count === 32) chunk.set(wordBytes, at); else chunk.set(wordBytes.subarray(0, count), at); }" +
      " export function spill(chunk, from, count, into) {" +
      " const view = new DataView(chunk.buffer, chunk.byteOffset + from, count); let at = 0;" +
      " for (; count - at >= 32; at += 32) into(view.getInt32(at, true), view.getInt32(at + 4, true)," +
      " view.getInt32(at + 8, true), view.getInt32(at + 12, true), view.getInt32(at + 16, true)," +
      " view.getInt32(at + 20, true), view.getInt32(at + 24, true), view.getInt32(at + 28, true));" +
      " if (at < count) { wordBytes.fill(0); wordBytes.set(chunk.subarray(from + at, from + count));" +
      " into(words.getInt32(0, true), words.getInt32(4, true), words.getInt32(8, true), words.getInt32(12, true)," +
      " words.getInt32(16, true), words.getInt32(20, true), words.getInt32(24, true), words.getInt32(28, true)); } }" +
      // allocate
      " export function allocate(n) { return Buffer.allocUnsafe(n); }"
}

/** Inline JS helper module batching hot Node/buffer operations into single Wasm-to-JS calls to avoid per-step JS FFI
  * overhead.
  */
@js.native
@JSImport(NodeGlueModule.Address, JSImport.Namespace)
private[node] object NodeGlue extends js.Object {

  /** Copies `count` bytes from `memory` at `offset` and writes them to `socket` (returning `count`), or returns `-1`
    * without writing if `socket` still has buffered outgoing bytes.
    */
  def putFrom(socket: js.Dynamic, memory: ArrayBuffer, offset: Int, count: Int): Int = js.native

  /** Copies `count` bytes from `memory` at `offset` and sends them as a datagram via `socket` to `host`:`port` (or to
    * the connected peer if `host` is undefined), invoking `sent` on completion.
    */
  def sendFrom(
      socket: js.Dynamic,
      memory: ArrayBuffer,
      offset: Int,
      count: Int,
      port: Int,
      host: js.UndefOr[String],
      sent: js.Function1[js.Dynamic, Unit]
  ): Unit = js.native

  /** Writes `chunk` to `socket`, with no callback. */
  def put(socket: js.Dynamic, chunk: Uint8Array): Unit = js.native

  /** Copies `count` bytes of `chunk`, from `from`, into `memory` at `offset`. */
  def copyIn(chunk: Uint8Array, from: Int, count: Int, memory: ArrayBuffer, offset: Int): Unit = js.native

  /** Copies `count` bytes of `memory`, from `offset`, into `chunk` at `at`. */
  def copyOut(memory: ArrayBuffer, offset: Int, count: Int, chunk: Uint8Array, at: Int): Unit = js.native

  /** Writes up to 32 bytes (`count`) from eight little-endian 32-bit words into `chunk` starting at `at`. */
  def pour(chunk: Uint8Array, at: Int, count: Int, a: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int, h: Int)
      : Unit =
    js.native

  /** Streams `count` bytes from `chunk` (starting at `from`) to `into` in 32-byte chunks of eight little-endian 32-bit
    * words, zero-padding the final chunk.
    */
  def spill(
      chunk: Uint8Array,
      from: Int,
      count: Int,
      into: js.Function8[Int, Int, Int, Int, Int, Int, Int, Int, Unit]
  ): Unit = js.native

  /** Allocates an uninitialized `Uint8Array` of `n` bytes via `Buffer.allocUnsafe` (using Node's slab pool for small
    * sizes).
    */
  def allocate(n: Int): Uint8Array = js.native
}
