package gears.async.io
package node

import gears.async.io.testkit.ContractSuite

import scala.scalajs.js

/** Base suite for Node.js backend tests: wraps each test body in `js.async` so `NodeBackend` runs can suspend via JSPI
  * and completes when the returned `js.Promise` settles.
  */
trait NodeSuite extends ContractSuite {
  override def test(options: munit.TestOptions)(body: => Any)(using loc: munit.Location): Unit =
    super.test(options) {
      js.async {
        val result: Any = body // a block of its own: `js.async` takes no by-name argument as it is
        result
      }.toFuture
    }
}
