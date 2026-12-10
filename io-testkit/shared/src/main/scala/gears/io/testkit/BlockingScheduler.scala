package gears.io.testkit

/** provides access to the systems scheduler. */
private[gears] trait BlockingScheduler {
  def sleep(millis: Long): Unit
}
