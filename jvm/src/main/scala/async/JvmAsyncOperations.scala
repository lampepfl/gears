package gears.async

object JvmAsyncOperations extends AsyncOperations:
  override def sleep(millis: Long)(using Async): Unit =
    jvmInterruptible(Thread.sleep(millis))

  /** Yields the caller's thread. Throws a cancellation if the caller has been cancelled, before the yield or during it,
    * as the yield of other platforms does, so a computation that yields as it goes can be cancelled.
    */
  override def `yield`()(using async: Async): Unit =
    if async.group.isCancelled then throw new GearsCancellationException()
    Thread.`yield`()
    if async.group.isCancelled then throw new GearsCancellationException()

  /** Runs `fn` in a [[cancellationScope]] where it will be interrupted (as a Java thread) upon cancellation.
    *
    * Note that `fn` will need to handle both [[java.util.concurrent.CancellationException]] (when performing Gears
    * operations such as `.await`) *and* [[java.lang.InterruptedException]], so the intended use case is usually to wrap
    * interruptible Java operations, containing `fn` to a narrow scope.
    */
  def jvmInterruptible[T](fn: => T)(using Async): T =
    val th = Thread.currentThread()
    cancellationScope(() => th.interrupt()):
      try fn
      catch case _: InterruptedException => throw new GearsCancellationException()
