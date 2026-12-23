import gears.async.*
import gears.async.default.given

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.util.Success

/** What a source tells a listener, it tells holding no monitor of its own: as the listener is told, another thread can
  * use the source. A listener that is told may wait for other locks, and a monitor held over that is one side of a
  * deadlock; here the other side is a thread that the listener waits for, so that each case is decided, not raced.
  */
class MonitorBehavior extends munit.FunSuite:

  /** Whether `body`, on a thread of its own, ends while this one waits for it. */
  private def elsewhere(body: => Unit): Boolean =
    val ended = new CountDownLatch(1)
    val thread = new Thread(() =>
      body
      ended.countDown()
    )
    thread.setDaemon(true)
    thread.start()
    ended.await(5, TimeUnit.SECONDS)

  /** A listener that, as it is told, has `use` run on another thread and keeps whether it ended. */
  private class Told[T](use: () => Unit):
    val free = new AtomicReference[java.lang.Boolean | Null](null)
    val told = new CountDownLatch(1)
    val listener: Listener[T] = Listener: (_, _) =>
      free.set(elsewhere(use()))
      told.countDown()

    def check(what: String): Unit =
      val wasTold = told.await(20, TimeUnit.SECONDS)
      assert(wasTold, s"the listener was not told $what")
      assertEquals(free.get(), java.lang.Boolean.TRUE, s"the source was held as its listener was told $what")

  test("a future that has completed is free as it tells a listener that comes after") {
    val promise = Future.Promise[Int]()
    promise.complete(Success(1))
    val future = promise.asFuture
    val told = Told[scala.util.Try[Int]](() => future.onComplete(Listener((_, _) => ())))
    future.onComplete(told.listener)
    told.check("of what the future came to")
  }

  test("a timer is free as it tells a listener of a tick") {
    Async.blocking:
      val timer = Timer(10.millis)
      val told = Told[timer.TimerEvent](() => timer.src.onComplete(Listener((_, _) => ())))
      timer.src.onComplete(told.listener)
      val running = Future(timer.run())
      try told.check("of a tick")
      finally
        timer.cancel()
        running.awaitResult
  }

  test("a timer is free as it tells a listener that it is cancelled") {
    val timer = Timer(10.millis)
    val told = Told[timer.TimerEvent](() => timer.src.onComplete(Listener((_, _) => ())))
    timer.src.onComplete(told.listener)
    timer.cancel()
    told.check("that the timer was cancelled")
  }

  test("a future is free as it is cancelled by a group that was cancelled before it joined") {
    val group = CompletionGroup()
    group.cancel()
    val free = new AtomicReference[java.lang.Boolean | Null](null)
    val made = new AtomicReference[Future[Int] | Null](null)
    val future = Future.withResolver[Int]: resolver =>
      resolver.onCancel: () =>
        free.set(elsewhere(made.get().nn.onComplete(Listener((_, _) => ()))))
        resolver.rejectAsCancelled()
    made.set(future)
    future.link(group)
    assertEquals(free.get(), java.lang.Boolean.TRUE, "the future was held as it was cancelled")
  }

  // Not a future, which says for itself how it is linked: any other thing that can be cancelled.
  test("what can be cancelled is free as it is cancelled by a group that was cancelled before it joined") {
    val group = CompletionGroup()
    group.cancel()
    val free = new AtomicReference[java.lang.Boolean | Null](null)
    val member: Cancellable = new Cancellable:
      def cancel(): Unit = free.set(elsewhere(this.unlink(): Unit))
    member.link(group)
    assertEquals(free.get(), java.lang.Boolean.TRUE, "what joined the group was held as it was cancelled")
  }

  // Two races of the same two futures, the one the other way round, each told by the future it has first while the
  // other is: each then goes to drop itself from the future the other is told by. Each listener, as it is told, waits
  // for the other to be told too, so that both threads are where the cycle is before either goes on.
  test("two races of the same two futures, the other way round from one another, both end") {
    val one = Future.Promise[Int]()
    val other = Future.Promise[Int]()
    one.complete(Success(1))
    other.complete(Success(2))
    val both = new java.util.concurrent.CyclicBarrier(2)
    val together = new java.util.concurrent.atomic.AtomicInteger(0)
    def told[T]: Listener[T] = Listener: (_, _) =>
      try
        both.await(10, TimeUnit.SECONDS)
        together.incrementAndGet(): Unit
      catch case _: Exception => ()
    val ended = new CountDownLatch(2)
    def racing(first: Future[Int], second: Future[Int]): Unit =
      val thread = new Thread(() =>
        Async.race(first, second).onComplete(told)
        ended.countDown()
      )
      thread.setDaemon(true)
      thread.start()
    racing(one.asFuture, other.asFuture)
    racing(other.asFuture, one.asFuture)
    val bothEnded = ended.await(20, TimeUnit.SECONDS)
    assert(bothEnded, "two races of the same futures held one another")
    assertEquals(together.get(), 2, "the races were not told at the same time, so nothing was put to the test")
  }

  // The listeners of a timer are guarded by its source's monitor: one is not dropped while another thread has it, as
  // a tick does while it takes them.
  test("a timer's listener is not dropped while the timer's monitor is another's, and is not told once it is") {
    Async.blocking:
      val timer = Timer(10.millis)
      val told = new CountDownLatch(1)
      val listener: Listener[timer.TimerEvent] = Listener((_, _) => told.countDown())
      timer.src.onComplete(listener)
      val dropped = new CountDownLatch(1)
      val dropping = new Thread(() =>
        timer.src.dropListener(listener)
        dropped.countDown()
      )
      dropping.setDaemon(true)
      val through = timer.src.synchronized:
        dropping.start()
        dropped.await(2, TimeUnit.SECONDS)
      assert(!through, "a listener was dropped from a timer whose monitor was another thread's")
      val wasDropped = dropped.await(10, TimeUnit.SECONDS)
      assert(wasDropped, "a listener was not dropped once the monitor was free")
      val running = Future(timer.run())
      try
        val wasTold = told.await(200, TimeUnit.MILLISECONDS)
        assert(!wasTold, "a listener that was dropped was told of a tick")
      finally
        timer.cancel()
        running.awaitResult
  }
