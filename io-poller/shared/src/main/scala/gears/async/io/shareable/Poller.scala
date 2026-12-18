package gears.async.io.shareable

/** Platform-specific event-polling primitive mixed into a `Worker` (via `TimerHeapImpl` and `PoolSource`).
  *
  * Waits for I/O readiness, the next timer deadline (`waitForDeadline`), or an external `wake()`, polling without
  * blocking when `isEmpty()` is `false`. Implementations also receive the current driving thread (`setDrivingThread`)
  * and report permanent poll failure via `pollerFailed`.
  */
trait Poller extends AutoCloseable {

  /** Worker identifier for diagnostics and logging. */
  protected def id: Int

  /** Interrupts a current or imminent `waitForDeadline` call so the driver re-checks tasks and timers. */
  protected def wake(): Unit

  /** Whether the owner has no immediately runnable work; when `false`, `waitForDeadline` polls without blocking. */
  protected def isEmpty(): Boolean

  /** Polls for readiness events, blocking at most until `deadlineTask` (a `System.nanoTime()` timestamp, or `< 0` for
    * no deadline) or until `wake()` is called. Polls without blocking if `!isEmpty()` or the deadline has elapsed.
    */
  protected def waitForDeadline(deadlineTask: Long): Unit

  /** Records `thread` as the thread currently driving this poller (the caller of `waitForDeadline`). */
  protected def setDrivingThread(thread: Thread): Unit = ()

  /** Called when the poller can no longer poll for readiness and has given up, passing the `failure`. The owner decides
    * how to handle the failure while the poller continues waiting for deadlines and wake-ups without readiness polling.
    */
  protected def pollerFailed(failure: Throwable): Unit = ()
}
