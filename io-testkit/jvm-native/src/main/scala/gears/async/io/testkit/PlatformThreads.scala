package gears.async.io
package testkit

import gears.io.testkit.BlockingScheduler

/** provides access to the systems scheduler. */
private[testkit] object PlatformThreads extends BlockingScheduler {
  def sleep(millis: Long): Unit = Thread.sleep(millis)

  def waitForever(): Nothing = {
    while true do
      try Thread.sleep(Long.MaxValue)
      catch case _: InterruptedException => ()
    throw new IllegalStateException("unreachable")
  }
}
