package gears.async.io
package eventpolling

import gears.async.Async
import gears.async.AsyncSupport
import gears.async.Future
import gears.async.Future.Promise
import gears.async.io.poller.*
import gears.async.io.shareable.HandleOwner
import gears.async.io.shareable.MonitorPoller
import gears.async.io.shareable.RepeatableAbstractTimerHeapOp
import gears.async.io.shareable.TimerHeapOp.CancelledSentinel
import gears.async.io.shareable.Worker
import gears.async.io.shareable.WorkpoolScheduler
import gears.async.native.NativeSuspend

import java.util.concurrent.CancellationException
import scala.concurrent.TimeoutException
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

/** Test operation with no intrinsic deadline (like a read): only an explicit timeout puts it on the timer heap. */
private[eventpolling] final class WaitingOp extends RepeatableAbstractTimerHeapOp, HeldOnOwnKind[WaitingOp] {
  def wakeup(resumedAt: Long): Try[Unit] = WorkpoolScheduler.SuccessUnit
}

private[eventpolling] object WaitingOps extends Interface {
  type Op = WaitingOp
  def timer(duration: FiniteDuration): Op & Repeatable = ???
  def deadlineTimer(nanoTime: Long): Op & Repeatable & gears.async.io.Deadline = ???
}

private[eventpolling] object WaitingBackend extends Backend {
  type Interface = WaitingOps.type
  def pool(bufferSize: Int, buffers: Int): BufferPool = ???
  private[io] def run[T](program: Io[Interface] ?=> Async.Spawn ?=> T): T = ???
}

/** Single-worker test scheduler executing tasks cooperatively in submission order. */
private[eventpolling] final class WaitingScheduler
    extends WorkpoolScheduler[WaitingOps.type](WaitingBackend, WaitingOps, 1)
    with NativeSuspend {
  override protected def selectWorker() = workerOfCurrentThread()
  override def makeWorker(id: Int, owner: HandleOwner) = new Worker(id, owner) with MonitorPoller {
    type Op = WaitingOp
    override def performOp(op: WaitingOp)(using Async): Unit = {
      if op.hasDeadline then op.holdTimerOn(this)
      op.parkUntilSettled()
    }
  }
}

class NoDeadlineOpSuite extends munit.FunSuite {
  override def munitTimeout: Duration = 60.seconds

  private def onPool[T](program: Io[WaitingOps.type] ?=> Async.Spawn ?=> T): T = {
    val pool = WaitingScheduler()
    given poolSupport: (AsyncSupport { type Scheduler = pool.Scheduler }) = pool
    given poolScheduler: pool.Scheduler = pool
    try Async.blocking(Future(program(using pool)).await)
    finally pool.shutdown()
  }

  private def isCancelled(outcome: Try[Unit]): Boolean = outcome match {
    case Failure(_: CancellationException) => true
    case _                                 => false
  }

  test("cancelling the performer of an op with no deadline settles the op as cancelled, with nothing to fire it") {
    onPool { io ?=>
      val op = WaitingOp()
      val started = Promise[Unit]()
      val performer = Future {
        started.complete(Success(()))
        io.perform(op)
      }
      started.asFuture.await
      performer.cancel()
      val outcome = performer.awaitResult
      assert(isCancelled(outcome), outcome.toString)
      assert(op.settled)
      assertEquals(op.poll(), Some(CancelledSentinel))
      assert(!op.claimAtDeadline())
    }
  }

  test("a group ending with an op with no deadline pending finishes") {
    onPool { io ?=>
      val started = Promise[Unit]()
      Async.group {
        Future {
          started.complete(Success(()))
          io.perform(WaitingOp())
        }
        started.asFuture.await
      }
    }
  }

  test("an op with no deadline can be performed again after a cancel, and completed by what completes it") {
    onPool { io ?=>
      val op = WaitingOp()
      val started = Promise[Unit]()
      val cancelled = Future {
        started.complete(Success(()))
        io.perform(op)
      }
      started.asFuture.await
      cancelled.cancel()
      cancelled.awaitResult: Unit

      val performer = Future(io.perform(op))
      summon[Async].scheduler.execute(() => if op.claimAtDeadline() then op.timerWakeup(System.nanoTime()))
      assertEquals(performer.awaitResult, Success(()))
    }
  }

  test("a time limit fails an op with no deadline of its own") {
    onPool { io ?=>
      val outcome = Future(io.perform(WaitingOp(), 20.millis)).awaitResult
      assert(outcome.failed.toOption.exists(_.isInstanceOf[TimeoutException]), outcome.toString)
    }
  }

  test("a cancel takes an op off the heap, where a time limit put it") {
    onPool { io ?=>
      val op = WaitingOp()
      val started = Promise[Unit]()
      val performer = Future {
        started.complete(Success(()))
        io.perform(op, 60.seconds)
      }
      started.asFuture.await
      val cancelledAt = System.nanoTime()
      performer.cancel()
      val outcome = performer.awaitResult
      assert(isCancelled(outcome), outcome.toString)
      assert(System.nanoTime() - cancelledAt < 10_000_000_000L, "it waited for the time limit")
    }
  }

  test("a deadline already passed, even a negative one, is on the heap and fires") {
    given EventPollingBackend.type = EventPollingBackend
    Io.run { io ?=>
      io.perform(io.ops.deadlineTimer(-5L))
    }
  }
}
