package gears.async.io.shareable

trait Poller extends AutoCloseable {
  protected def id: Int
  protected def wake(): Unit
  protected def isEmpty(): Boolean
  protected def waitForDeadline(deadlineTask: Long): Unit

  /** Records `thread` as the thread currently driving this poller (the caller of `waitForDeadline`). */
  protected def drivenBy(thread: Thread): Unit = ()

  /** Called when the poller can no longer poll for readiness and has given up, passing the `failure`. The owner decides
    * how to handle the failure while the poller continues waiting for deadlines and wake-ups without readiness polling.
    */
  protected def pollerFailed(failure: Throwable): Unit = ()
}
