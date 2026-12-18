package gears.async.io.shareable

import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport

/** JS module that creates and resolves `js.Promise`s in a single Wasm-to-JS call without calling back into Wasm for the
  * executor function.
  *
  * Source: `io-poller/js/src/main/js/gears/async/io/shareable/Promises.mjs` (the build generates
  * `PromisesModule.Address`, a `data:` URL of it).
  */
@js.native
@JSImport(PromisesModule.Address, JSImport.Namespace)
private[io] object Promises extends js.Object {

  /** Creates a `js.Promise` storing its `resolve` function internally for `Promises.resolve`. */
  def make(): js.Promise[Any] = js.native

  /** Resolves a promise created by `make` with `item` (subsequent calls are ignored by JS Promise semantics). */
  def resolve(promise: js.Promise[Any], item: Any): Unit = js.native
}
