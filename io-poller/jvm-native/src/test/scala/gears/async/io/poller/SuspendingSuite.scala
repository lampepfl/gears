package gears.async.io
package poller

import gears.async.Async
import gears.async.default.given

/** Base test suite for running gears `Async` programs synchronously on JVM and Scala Native via `Async.blocking`. */
abstract class SuspendingSuite extends munit.FunSuite {

  /** Runs `body` inside `Async.blocking` and returns its result. */
  protected def blocking[T](body: Async.Spawn ?=> T): T = Async.blocking(body)
}
