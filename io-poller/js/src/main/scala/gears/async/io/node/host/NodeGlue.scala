package gears.async.io.node.host

import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport
import scala.scalajs.js.typedarray.ArrayBuffer
import scala.scalajs.js.typedarray.Uint8Array

/** JS helper module batching hot Node/buffer operations into single Wasm-to-JS calls to avoid per-step JS FFI overhead.
  *
  * Source: `io-poller/js/src/main/js/gears/async/io/node/host/NodeGlue.mjs` (the build generates
  * `NodeGlueModule.Address`, a `data:` URL of it).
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
