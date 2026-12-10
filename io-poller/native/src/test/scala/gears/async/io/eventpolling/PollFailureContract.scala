package gears.async.io
package eventpolling

import gears.async.Async
import gears.async.AsyncSupport
import gears.async.Future

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.util.Failure

/** Fault-injection mixin for schedulers whose poll calls can be forced to fail in tests. */
trait FailingPolls {

  /** When `true`, every poll call on every worker fails via `failPoll`. */
  val failing = new AtomicBoolean(false)

  /** Total count of injected poll failures. */
  val failedPolls = new AtomicInteger(0)

  /** Increments `failedPolls` and throws a synthetic `IOException`. */
  protected final def failPoll(): Nothing = {
    failedPolls.incrementAndGet()
    throw new IOException("Failed to poll events: injected")
  }
}

/** Contract verifying that repeated poll failures cause a worker to abandon its event queue, report a single fatal
  * failure to the pool, and keep running tasks/timers so the program can unwind. Subclasses supply `failingPool`.
  */
trait PollFailureContract extends munit.FunSuite {
  override def munitTimeout: Duration = 60.seconds

  /** Creates a `workers`-worker pool whose polls fail whenever `failing` is set. */
  protected def failingPool(workers: Int): EventPollingScheduler & FailingPolls

  private def pipe(io: EventPollingScheduler)(using Async): (EventPollingReadable, EventPollingWritable) = {
    val read = Slot[EventPollingReadable]()
    val write = Slot[EventPollingWritable]()
    io.perform(EventPollingOps.pipe(read, write))
    (read.clear(), write.clear())
  }

  /** Runs `body` while suppressing default uncaught-exception logging from expected worker failures. */
  private def quietly[T](body: => T): T = {
    val before = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler((_, _) => ())
    try body
    finally Thread.setDefaultUncaughtExceptionHandler(before)
  }

  test("workers that give their queue up report it once each, and still run tasks, timers and wake-ups") {
    quietly {
      val pool = failingPool(2)
      given poolSupport: (AsyncSupport { type Scheduler = pool.Scheduler }) = pool
      given poolScheduler: pool.Scheduler = pool
      try
        Async.blocking(Future {
          pool.perform(EventPollingOps.timer(1))
          assert(pool.fatalFailure == null)
          pool.failing.set(true)
          // Timers are the workers' own heaps, which need no queue: this one sees the failure through.
          val deadline = System.nanoTime() + 5_000_000_000L
          while pool.fatalFailure == null && System.nanoTime() < deadline do pool.perform(EventPollingOps.timer(1))
          val failure = pool.fatalFailure
          assert(failure.isInstanceOf[IOException], String.valueOf(failure))
          assert(failure.getMessage().contains("gave up"), failure.getMessage())

          // Given up, not retried for ever: after a moment no more polls are made.
          pool.perform(EventPollingOps.timer(50))
          val polls = pool.failedPolls.get()
          pool.perform(EventPollingOps.timer(50))
          assertEquals(pool.failedPolls.get(), polls)
          assert(polls <= 2 * 3, s"$polls failed polls for two workers")

          // Tasks from here and from other threads, and what waits on them, still run.
          assertEquals(List.tabulate(8)(i => Future(i * 2)).map(_.await).sum, 56)
          val fromOutside = Future.Promise[Int]()
          new Thread(() => { Thread.sleep(20); fromOutside.complete(scala.util.Success(7)) }).start()
          assertEquals(fromOutside.await, 7)
        }.await)
      finally pool.shutdown()
    }
  }

  test("the failure cancels the program, and an op that waited on a handle is cancelled with it") {
    quietly {
      val pool = failingPool(2)
      given poolSupport: (AsyncSupport { type Scheduler = pool.Scheduler }) = pool
      given poolScheduler: pool.Scheduler = pool
      try
        // As `EventPollingBackend.run` runs a program: under the pool's group, which a fatal failure cancels.
        val outcome = Async.blocking {
          Async.withNewCompletionGroup(pool.rootGroup)(Future {
            val (in, out) = pipe(pool)
            val reader = Future(pool.perform(EventPollingOps.read(in, ByteBuffer.allocate(1))))
            pool.perform(EventPollingOps.timer(20)) // it waits, on a queue that is about to fail
            pool.failing.set(true)
            reader.awaitResult
          }.awaitResult)
        }
        assert(pool.fatalFailure.isInstanceOf[IOException], String.valueOf(pool.fatalFailure))
        outcome match
          case Failure(_: CancellationException)                     => () // the program itself was cancelled
          case scala.util.Success(Failure(_: CancellationException)) => () // or saw its reader cancelled first
          case other                                                 => fail(s"not cancelled: $other")
      finally pool.shutdown()
    }
  }
}
