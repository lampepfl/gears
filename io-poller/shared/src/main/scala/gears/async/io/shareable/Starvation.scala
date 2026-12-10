package gears.async.io.shareable

/** Starvation detection and mitigation for pool workers blocked from running their tasks and timers.
  *
  * Each worker runs tasks cooperatively, advancing to the next only when the current task suspends (in `perform` or
  * `await`) or completes. A task that blocks the worker thread or runs CPU-bound code without yielding stalls all other
  * tasks, timers, and handle readiness events assigned to that worker. To avoid unnecessary hangs, the pool migrates
  * queued tasks from a stalled worker's inbox to a healthy worker while the stall persists (timers and handle readiness
  * events remain bound to the worker and must wait), and invokes the pool's starvation handler—defaulting to
  * `printWarning` on stderr, or a failure hook in tests.
  */
object Starvation {

  /** Details of a detected worker stall: the stalled `worker` thread, how long (`keptNanos`) tasks or timers had been
    * waiting when noticed, and `movedTasks` migrated to another worker (`0` if only timers were waiting, if all other
    * workers were also stalled, or in a single-worker pool).
    */
  final class Report(val worker: Thread, val keptNanos: Long, val movedTasks: Int = 0) {

    /** Whether queued tasks were migrated to another worker (and incoming tasks will continue to be redirected while
      * this worker remains stalled).
      */
    def relieved: Boolean = movedTasks > 0

    /** Stack trace captured from the stalled worker thread when detected, or empty if unavailable on this platform. */
    val stack: Array[StackTraceElement] =
      try worker.getStackTrace()
      catch case _: Throwable => new Array[StackTraceElement](0)

    def message: String = {
      val text = new StringBuilder
      text.append(worker.getName()).append(" was blocked for ").append(keptNanos / 1_000_000L)
      text.append(" ms with work waiting. Use `io.ops.blocking` for blocking code, or `AsyncOperations.yield` in a")
      text.append(" long computation. ")
      if relieved then text.append("Waiting tasks were moved to another worker; its timers and handles still wait.")
      else text.append("Nothing could be moved to another worker.")
      stack.foreach(frame => text.append("\n\tat ").append(frame))
      text.toString
    }

    override def toString: String = message
  }

  /** Default starvation detection threshold (100 ms). */
  inline val DefaultThresholdMillis = 100L

  /** System property (with environment variable fallback) setting the starvation threshold in milliseconds at startup.
    * Values <= 0 disable starvation monitoring.
    */
  inline val ThresholdProperty = "gears.io.starvationThresholdMillis"
  inline val ThresholdVariable = "GEARS_IO_STARVATION_THRESHOLD_MILLIS"

  private def configuredMillis: Long = {
    var text = System.getProperty(ThresholdProperty)
    if text == null then text = System.getenv(ThresholdVariable)
    if text == null then DefaultThresholdMillis
    else
      try text.trim.toLong
      catch
        case _: NumberFormatException =>
          System.err.println(s"[gears] warning: not a number of milliseconds, ignored: $text")
          DefaultThresholdMillis
  }

  /** Configured starvation threshold in nanoseconds (see `ThresholdProperty`), shared by all pools. A worker with
    * waiting tasks or due timers that fails to start a new turn within this time is reported. Values <= 0 disable
    * monitoring and omit the monitor thread.
    */
  val thresholdNanos: Long = {
    val millis = configuredMillis
    if millis > Long.MaxValue / 1_000_000L then Long.MaxValue else millis * 1_000_000L
  }

  /** Callback invoked on the pool's monitor thread once per detected worker stall. */
  type Handler = Report => Unit

  /** Default starvation handler that prints a warning to standard error. */
  val printWarning: Handler = report => System.err.println(s"[gears] warning: ${report.message}")
}
