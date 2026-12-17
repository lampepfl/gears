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
      assert(told.await(20, TimeUnit.SECONDS), s"the listener was not told $what")
      assertEquals(free.get(), java.lang.Boolean.TRUE, s"the source was held as its listener was told $what")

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
      assert(dropped.await(10, TimeUnit.SECONDS), "a listener was not dropped once the monitor was free")
      val running = Future(timer.run())
      try assert(!told.await(200, TimeUnit.MILLISECONDS), "a listener that was dropped was told of a tick")
      finally
        timer.cancel()
        running.awaitResult
  }
