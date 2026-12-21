package gears.async.io
package testkit

import gears.io.testkit.BlockingScheduler

import scala.scalajs.js
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

/** provides access to the systems scheduler. */
private[testkit] object PlatformThreads extends BlockingScheduler {
  def sleep(millis: Long): Unit =
    throw new UnsupportedOperationException("Scala.js has one thread, and no way to block it")

  def waitForever(): Nothing = {
    // The interval keeps the event loop from running empty, which would end the process.
    js.Dynamic.global.setInterval((() => ()): js.Function0[Unit], 60000)
    js.await(new js.Promise[Unit]((_, _) => ()))
    throw new IllegalStateException("unreachable")
  }
}
