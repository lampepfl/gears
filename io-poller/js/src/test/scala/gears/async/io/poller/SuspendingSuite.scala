package gears.async.io
package poller

import gears.async.Async
import gears.async.js.UnsafeJsAsyncFromSync

import scala.scalajs.js

/** Base test suite for running Gears `Async` programs on Scala.js by wrapping each test in `js.async` for JSPI
  * suspension.
  */
abstract class SuspendingSuite extends munit.FunSuite {
  override def test(options: munit.TestOptions)(body: => Any)(using loc: munit.Location): Unit =
    super.test(options) {
      js.async {
        val result: Any = body // a block of its own: `js.async` takes no by-name argument as it is
        result
      }.toFuture
    }

  /** Runs `body` inside `Async.fromSync` (suspending via JSPI) and returns its result. */
  protected def blocking[T](body: Async.Spawn ?=> T): T = Async.fromSync(using UnsafeJsAsyncFromSync)(body)
}
