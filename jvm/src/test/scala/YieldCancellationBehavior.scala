import gears.async.AsyncOperations
import gears.async.default.given
import gears.async.{Async, Future}

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import scala.concurrent.duration.{Duration, DurationInt}
import scala.util.Failure

class YieldCancellationBehavior extends munit.FunSuite:
  override def munitTimeout: Duration = 10.seconds

  test("a computation that yields as it goes is cancelled where it yields"):
    Async.blocking:
      val started = CountDownLatch(1)
      val computing = Future:
        started.countDown()
        while true do AsyncOperations.`yield`()
      started.await()
      computing.cancel()
      val result = computing.awaitResult
      assert(result match { case Failure(_: CancellationException) => true; case _ => false }, result)

  test("a yield goes on while its caller is not cancelled"):
    Async.blocking:
      val result = Future { for _ <- 1 to 100 do AsyncOperations.`yield`(); 1 }.awaitResult
      assertEquals(result.get, 1)
