package gears.async.io
package poller

import gears.async.Async
import gears.async.io.shareable.Starvation
import gears.async.io.testkit.ContractSuite

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.util.Failure

/** Test mixin that detects worker starvation (see `Starvation`) when a task blocks or monopolizes a worker thread while
  * other tasks wait.
  *
  * On failure, the stalled worker thread is interrupted so blocking tasks (such as lock waits or sleeps) fail and let
  * the test finish with the starvation report. If a task ignores interruption (e.g., an infinite loop), the report is
  * written to `FailsOnStarvation.Log` and the test process exits after `GraceMillis` rather than hanging.
  *
  * By default, tests are not failed immediately (`FailsOnStarvation.budgetMillis` defaults to one minute) because a
  * busy host or runtime overhead can transiently stall a worker; the report is logged immediately and only triggers
  * failure if the test is still running after the budget elapses.
  *
  * Active only when `PollerPlatform.failsOnStarvation` is `true` (on the JVM, class loading and JIT compilation can
  * stall workers transiently, so reports are only printed).
  */
trait FailsOnStarvation extends ContractSuite {
  private val starved = new ConcurrentLinkedQueue[Starvation.Report]
  private val testsBegun = new AtomicInteger(0)
  private val testsEnded = new AtomicInteger(0)

  /** Number of pool workers used for each test run (defaults to available processors, matching `Io.run`). */
  protected def workers: Int = Runtime.getRuntime.availableProcessors

  /** Runs `body` on the platform's pool backend configured with `workers` workers and this suite's starvation handler.
    */
  override protected def running[T](body: Io[backend.Interface] ?=> Async.Spawn ?=> T): T =
    PollerPlatform.runOn(workers, onStarvation)(io ?=> body(using io.asInstanceOf[Io[backend.Interface]]))

  private val onStarvation: Starvation.Handler = report =>
    if !PollerPlatform.failsOnStarvation then Starvation.printWarning(report) else held(report)

  private def held(report: Starvation.Report): Unit = {
    val during = testsBegun.get()
    if testsEnded.get() < during then
      say(s"a worker was starved during test $during: ${report.message}")
      val budget = FailsOnStarvation.budgetMillis
      if budget <= 0 then failed(report, during)
      else
        val late = new Thread(() => {
          Thread.sleep(budget)
          if testsEnded.get() < during then
            say(s"test $during has not ended in the $budget ms since")
            failed(report, during)
        })
        late.setDaemon(true)
        late.start()
    else failed(report, during)
  }

  /** Records `report` to fail the active test, interrupts the stalled worker thread, and terminates the test process if
    * test `during` is still running after `GraceMillis`.
    */
  private def failed(report: Starvation.Report, during: Int): Unit = {
    starved.add(report): Unit
    report.worker.interrupt()
    if testsEnded.get() < during then
      val watchdog = new Thread(() => {
        Thread.sleep(FailsOnStarvation.GraceMillis)
        if testsEnded.get() < during then
          say(s"test $during has not ended since; ending the test process")
          System.exit(1)
      })
      watchdog.setDaemon(true)
      watchdog.start()
  }

  /** Writes `what` to both stdout and `FailsOnStarvation.Log` (Scala Native's test runner drops output from non-test
    * threads, and the process may exit shortly after).
    */
  private def say(what: String): Unit = {
    val line = s"${getClass.getName}: $what"
    println(line)
    try
      java.nio.file.Files.write(
        java.nio.file.Paths.get(FailsOnStarvation.Log),
        (line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),
        java.nio.file.StandardOpenOption.CREATE,
        java.nio.file.StandardOpenOption.APPEND
      ): Unit
    catch case _: java.io.IOException => ()
  }

  override def munitTestTransforms: List[TestTransform] =
    super.munitTestTransforms :+ new TestTransform(
      "starvation",
      test =>
        test.withBody { () =>
          starved.clear()
          testsBegun.incrementAndGet()
          test
            .body()
            .transform { outcome =>
              testsEnded.set(testsBegun.get())
              val report = starved.poll()
              if report == null then outcome
              else Failure(new AssertionError(s"a worker was starved during the test: ${report.message}"))
            }(using munitExecutionContext)
        }
    )
}

object FailsOnStarvation {
  inline val GraceMillis = 5000L

  /** Environment variable configuring `budgetMillis` in milliseconds. */
  inline val BudgetVariable = "GEARS_IO_TEST_STARVATION_BUDGET_MILLIS"

  /** Grace period in milliseconds after a starvation report before failing the test (defaults to 60s; `0` fails
    * immediately; configured via `BudgetVariable`). Allows transient stalls from shared CI hosts or Scala Native
    * 0.5.13's slow macOS stack unwinder (scala-native#5474, which stalls workers for hundreds of milliseconds when
    * cancelling many futures), while still failing genuinely stuck tests once the budget expires.
    */
  val budgetMillis: Long = {
    val text = System.getenv(BudgetVariable)
    if text == null then DefaultBudgetMillis
    else
      try text.trim.toLong
      catch
        case _: NumberFormatException => throw new IllegalArgumentException(s"$BudgetVariable is not a number: $text")
  }

  inline val DefaultBudgetMillis = 60_000L

  /** Log file path under `target` where starvation reports are also appended. */
  inline val Log = "target/starvation.log"
}
