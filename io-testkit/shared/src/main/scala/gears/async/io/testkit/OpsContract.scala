package gears.async.io
package testkit

import gears.async.Async
import gears.async.AsyncOperations.sleep
import gears.async.CompletionGroup
import gears.async.Future
import gears.async.withTimeout

import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration.*
import scala.util.Success

/** Timers, deadlines and program execution on every backend. No optional capability or handle fixture is required. */
trait OpsContract extends ContractSuite {

  test("a timer completes after its delay") {
    running { io ?=>
      val started = System.nanoTime()
      io.perform(io.ops.timer(20))
      assert(System.nanoTime() - started >= 20_000_000L, "the timer fired early")
    }
  }

  test("timers performed together complete in deadline order") {
    val fired = running { io ?=>
      val fired = scala.collection.mutable.ArrayBuffer.empty[Int]
      val timers = for delay <- List(90, 30, 60) yield Future {
        io.perform(io.ops.timer(delay))
        fired.synchronized(fired += delay): Unit
      }
      timers.foreach(_.await)
      fired.synchronized(fired.toList)
    }
    assertEquals(fired, List(30, 60, 90))
  }

  test("a repeatable timer starts its full delay at each performance, not at construction") {
    running { io ?=>
      val timer = io.ops.timer(10)
      io.perform(io.ops.timer(20))
      for _ <- 1 to 2 do {
        val started = System.nanoTime()
        io.perform(timer)
        assert(System.nanoTime() - started >= 10_000_000L, "the timer reused an earlier performance's deadline")
      }
    }
  }

  test("a timer of a duration finer than a millisecond completes no earlier than it") {
    running { io ?=>
      val started = System.nanoTime()
      io.perform(io.ops.timer(Duration(1500, java.util.concurrent.TimeUnit.MICROSECONDS)))
      assert(System.nanoTime() - started >= 1_500_000L, "the timer fired early")
    }
  }

  test("a deadline timer moved later completes at the new deadline, with no cancel, its first deadline passing") {
    running { io ?=>
      val start = System.nanoTime()
      val timer = io.ops.deadlineTimer(start + 20_000_000L)
      val waiting = Future(io.perform(timer))
      timer.moveTo(start + 80_000_000L)
      timer.moveTo(start + 120_000_000L) // moved again, as QUIC's timers are for almost every packet
      waiting.await
      assert(System.nanoTime() - start >= 120_000_000L, "it fired at a deadline it had left")
      assertEquals(timer.deadline, start + 120_000_000L)
    }
  }

  test("a deadline timer completes at once for a deadline passed, and performed again at its deadline as it stands") {
    running { io ?=>
      val timer = io.ops.deadlineTimer(System.nanoTime() - 1_000_000L)
      io.perform(timer)
      val start = System.nanoTime()
      timer.moveTo(start + 30_000_000L) // not pending: the next performance starts from it
      io.perform(timer)
      assert(System.nanoTime() - start >= 30_000_000L)
    }
  }

  test("a deadline timer's time limit fails it if the limit comes first, the deadline moved past it or not") {
    running { io ?=>
      val timer = io.ops.deadlineTimer(System.nanoTime() + 10_000_000L)
      val waiting = Future(io.perform(timer, 40.millis))
      timer.moveTo(System.nanoTime() + 60_000_000_000L)
      val failure = failureOf(waiting)
      assert(failure.isInstanceOf[TimeoutException], String.valueOf(failure))
    }
  }

  test("a timer with a shorter time limit fails with TimeoutException when the limit is up") {
    running { io ?=>
      val started = System.nanoTime()
      intercept[TimeoutException](io.perform(io.ops.timer(60_000), 20.millis))
      assert(System.nanoTime() - started < 30_000_000_000L)
      io.perform(io.ops.timer(1), 5.seconds) // a timer again, within its limit
    }
  }

  test("a timer with a time limit no shorter than its time completes") {
    val outcome = running { io ?=>
      val completed =
        for limit <- List(20, 21, 1000)
        yield
          try {
            io.perform(io.ops.timer(20), FiniteDuration(limit.toLong, "ms"))
            true
          } catch case _: TimeoutException => false
      completed.mkString(" ")
    }
    assertEquals(outcome, "true true true")
  }

  test("a timer's milliseconds and a time limit go beyond an Int's range, as far as a duration holds") {
    running { io ?=>
      val beyondInt = Int.MaxValue.toLong + 1
      val longest = Interface.MaxTimerMillis
      // Long timers wait, rather than wrapping to a short or a negative time: a short limit ends them.
      intercept[TimeoutException](io.perform(io.ops.timer(beyondInt), 20.millis))
      intercept[TimeoutException](io.perform(io.ops.timer(longest), 20.millis))
      intercept[TimeoutException](io.perform(io.ops.timer(Duration(Long.MaxValue, NANOSECONDS)), 20.millis))
      // Long limits leave a short timer to complete, rather than timing it out at once.
      io.perform(io.ops.timer(1), FiniteDuration(beyondInt, MILLISECONDS))
      io.perform(io.ops.timer(1), FiniteDuration(longest, MILLISECONDS))
      io.perform(io.ops.timer(1), Duration(Long.MaxValue, NANOSECONDS))
      // A limit as long as the timer does not end it early: both are still waiting when a shorter one is up.
      val both = Future(io.perform(io.ops.timer(longest), FiniteDuration(longest, MILLISECONDS)))
      io.perform(io.ops.timer(20))
      assert(both.poll().isEmpty, "a timer and its limit, both the longest, ended at once")
      both.cancel()
      both.awaitResult
      // Out of range is refused as the op is built.
      intercept[IllegalArgumentException](io.ops.timer(longest + 1))
      intercept[IllegalArgumentException](io.ops.timer(Long.MaxValue))
      intercept[IllegalArgumentException](io.ops.timer(-1L))
      intercept[IllegalArgumentException](io.sleep(longest + 1))
      intercept[IllegalArgumentException](io.sleep(-1L))
    }
  }

  test("a zero-duration timer and an expired deadline complete even with a zero time limit") {
    running { io ?=>
      io.perform(io.ops.timer(Duration.Zero), Duration.Zero)
      io.perform(io.ops.deadlineTimer(System.nanoTime() - 1), Duration.Zero)
    }
  }

  test("a timed-out timer can be reused for its full delay without receiving its previous completion") {
    running { io ?=>
      val timer = io.ops.timer(30)
      for _ <- 1 to 3 do {
        intercept[TimeoutException](io.perform(timer, 1.millis))
        val started = System.nanoTime()
        io.perform(timer, 5.seconds)
        assert(System.nanoTime() - started >= 30.millis.toNanos, "a previous performance completed this one")
      }
    }
  }

  test("separate timers at the same deadline all complete") {
    running { io ?=>
      val due = System.nanoTime() + 30.millis.toNanos
      val waiting = List.tabulate(100) { i =>
        val timer = io.ops.deadlineTimer(due)
        Future {
          io.perform(timer, 5.seconds)
          assert(System.nanoTime() - due >= 0, "a timer fired early")
          i
        }
      }
      val completed = waiting.map(_.await).sorted
      assertEquals(completed, (0 until 100).toList)
    }
  }

  test("moving a deadline earlier lets it complete within the performance's unchanged time limit") {
    running { io ?=>
      val timer = io.ops.deadlineTimer(System.nanoTime() + 60.seconds.toNanos)
      val waiting = Future(io.perform(timer, 5.seconds))
      io.perform(io.ops.timer(10))
      timer.moveTo(System.nanoTime() - 1)
      waiting.await
    }
  }

  test("a cancelled deadline timer can be moved and performed again without its old cancellation") {
    running { io ?=>
      val timer = io.ops.deadlineTimer(System.nanoTime() + 60.seconds.toNanos)
      val waiting = Future(io.perform(timer))
      io.perform(io.ops.timer(10))
      waiting.cancel()
      val cancelled = waiting.awaitResult.failed.toOption.exists(_.isInstanceOf[CancellationException])
      assert(cancelled)
      val next = System.nanoTime() + 30.millis.toNanos
      timer.moveTo(next)
      io.perform(timer, 5.seconds)
      assert(System.nanoTime() - next >= 0, "the old performance completed the new one")
    }
  }

  test("gears' sleep and withTimeout run on the backend's timers: the program's Io is its AsyncOperations") {
    val outcome = running { io ?=>
      val started = System.nanoTime()
      sleep(20)
      val slept = System.nanoTime() - started
      val timedOut =
        try {
          withTimeout(20.millis)(io.perform(io.ops.timer(60_000)))
          false
        } catch case _: TimeoutException => true
      s"${slept >= 20_000_000L} $timedOut"
    }
    assertEquals(outcome, "true true")
  }

  test("a cancelled timer stops waiting, and may be performed again") {
    val outcome = running { io ?=>
      val timer = io.ops.timer(60_000)
      val sleeping = Future(io.perform(timer))
      io.perform(io.ops.timer(20)) // so that the long timer is waiting
      val started = System.nanoTime()
      sleeping.cancel()
      val cancelled = sleeping.awaitResult.failed.toOption.exists(_.isInstanceOf[CancellationException])
      val waited = System.nanoTime() - started
      intercept[TimeoutException](io.perform(timer, 20.millis)) // the same op can wait again after cancellation
      s"$cancelled ${waited < 1_000_000_000L}"
    }
    assertEquals(outcome, "true true")
  }

  test("a future waiting on a deadline timer is released when another moves its deadline earlier, with no cancel") {
    val outcome = running { io ?=>
      val timer = io.ops.deadlineTimer(System.nanoTime() + 60_000_000_000L)
      val waiting = Future(io.perform(timer))
      io.perform(io.ops.timer(20)) // so that the timer is waiting
      val started = System.nanoTime()
      timer.moveTo(System.nanoTime() + 1_000_000L)
      val completed = waiting.awaitResult.isSuccess
      val waited = System.nanoTime() - started
      timer.moveTo(System.nanoTime() + 2_000_000L) // and again, later than now
      io.perform(timer)
      s"$completed ${waited < 10_000_000_000L}"
    }
    assertEquals(outcome, "true true")
  }

  test("an op a future performs is cancelled when the group the future was made in ends, which waits for it") {
    val outcome = running { io ?=>
      var waiting: Future[Unit] | Null = null
      val started = System.nanoTime()
      Async.group {
        waiting = Future(io.perform(io.ops.timer(60_000)))
      } // ends with the timer pending: the future is cancelled, and with it the op, before the group returns
      val waited = System.nanoTime() - started
      val cancelled = waiting.nn.awaitResult.failed.toOption.exists(_.isInstanceOf[CancellationException])
      s"$cancelled ${waited < 1_000_000_000L}"
    }
    assertEquals(outcome, "true true")
  }

  test("a failure of the program is rethrown") {
    intercept[IllegalStateException](running(throw new IllegalStateException("boom")))
  }

  test("a negative timer is refused as the op is built") {
    running { io ?=>
      intercept[IllegalArgumentException](io.ops.timer(-1))
      intercept[IllegalArgumentException](io.ops.timer(-1.millis))
    }
  }

  test("timers that complete at once, performed without end, let a sibling future run") {
    running { io ?=>
      val ran = new AtomicBoolean(false)
      val sibling = Future(ran.set(true))
      val timer = io.ops.timer(0)
      var performed = 0
      while !ran.get() && performed < 1_000_000 do {
        io.perform(timer)
        performed += 1
      }
      assert(ran.get(), s"$performed timers completed, and the future beside them never ran")
      sibling.await
    }
  }

  test("many short timers all complete") {
    running { io ?=>
      for round <- 1 to 300 do {
        val futures = for _ <- 1 to 16 yield Future(io.perform(io.ops.timer(0)))
        futures.foreach(_.await)
      }
    }
  }

  test("a timer cancelled as it fires leaves its next performance to run its full time") {
    running { io ?=>
      val delay = 300.micros
      val timer = io.ops.timer(delay)
      for round <- 1 to 500 do {
        val waiting = Future(io.perform(timer))
        val cancelAt = System.nanoTime() + delay.toNanos - 100_000L + (round % 20) * 10_000L // either side of it firing
        while System.nanoTime() < cancelAt do ()
        waiting.cancel()
        waiting.awaitResult: Unit
        val started = System.nanoTime()
        io.perform(timer)
        assert(System.nanoTime() - started >= delay.toNanos, s"round $round fired early")
      }
    }
  }

  test("a timer cancelled by a waiter resumed from the same batch of timers still finishes") {
    running { io ?=>
      for round <- 1 to 100 do {
        val deadline = System.nanoTime() + 5_000_000L
        // Many futures on one deadline: the first resumed cancels the rest, some of them resumed with it.
        val waiters = new Array[Future[Unit]](16)
        for i <- waiters.indices do
          waiters(i) = Future {
            io.perform(io.ops.deadlineTimer(deadline))
            for j <- waiters.indices if j != i && waiters(j) != null do waiters(j).cancel()
          }
        waiters.foreach(_.awaitResult)
      }
    }
  }

  test("a program ending with many timers pending cancels them, and ends without waiting for them") {
    val started = System.nanoTime()
    val waiters = running { io ?=>
      val waiters = for _ <- 1 to 1000 yield Future(io.perform(io.ops.timer(60_000)))
      io.perform(io.ops.timer(50)) // so that they are waiting
      waiters
    }
    val elapsed = System.nanoTime() - started
    // Half the timers' minute, not a few seconds: cancelling a future costs most where an exception does, and a
    // loaded machine multiplies it.
    assert(elapsed < 30_000_000_000L, s"it took ${elapsed / 1_000_000}ms, as if it waited for the timers")
    assert(waiters.forall(_.poll().exists(_.failed.toOption.exists(_.isInstanceOf[CancellationException]))))
  }

  test("an op that uses no handle is owned by no Io: performed with one program's, it is performed with another's") {
    var kept: AnyRef | Null = null
    running { io ?=>
      val timer = io.ops.timer(1) // repeatable
      io.perform(timer)
      kept = timer
    }
    running { io ?=>
      io.perform(kept.asInstanceOf[io.Op])
    }
  }

  // What `Backend.run` requires, and `Io.run` relies on to cancel a program when its process is told to end. A plain
  // await is cancelled with its group only inside a future; elsewhere this one goes on until the promise is completed.
  test("a program runs as a future: its own await is cancelled when its group is") {
    val cancelled = running { io ?=>
      val never = Future.Promise[Unit]()
      val group = CompletionGroup()
      Future {
        io.sleep(20)
        group.cancel()
        io.sleep(500)
        never.complete(Success(())) // only reached by a program whose await was not cancelled
      }
      try {
        Async.withNewCompletionGroup(group)(never.asFuture.await)
        false
      } catch case _: CancellationException => true
    }
    assert(cancelled, "the program's await went on after its group was cancelled")
  }
}
