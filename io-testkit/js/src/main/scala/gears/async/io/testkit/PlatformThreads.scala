package gears.async.io
package testkit

import gears.io.testkit.BlockingScheduler

/** provides access to the systems scheduler. */
private[testkit] object PlatformThreads extends BlockingScheduler {
  def sleep(millis: Long): Unit =
    throw new UnsupportedOperationException("Scala.js has one thread, and no way to block it")
}
