package gears.async.io.shareable

import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport

/** Inline JS module (encoded as a `data:` URL with no `?`, `#`, or `%` characters) that creates and resolves
  * `js.Promise`s in a single Wasm-to-JS call without calling back into Wasm for the executor function.
  */
private[io] object PromisesModule {
  final val Address =
    "data:text/javascript," +
      "export function make() { let resolve; const promise = new Promise((r) => { resolve = r; });" +
      " promise.gearsResolve = resolve; return promise; }" +
      " export function resolve(promise, item) { promise.gearsResolve(item); }"
}

@js.native
@JSImport(PromisesModule.Address, JSImport.Namespace)
private[io] object Promises extends js.Object {

  /** Creates a `js.Promise` storing its `resolve` function internally for `Promises.resolve`. */
  def make(): js.Promise[Any] = js.native

  /** Resolves a promise created by `make` with `item` (subsequent calls are ignored by JS Promise semantics). */
  def resolve(promise: js.Promise[Any], item: Any): Unit = js.native
}
