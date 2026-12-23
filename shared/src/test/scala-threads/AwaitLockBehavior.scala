import gears.async.*
import gears.async.default.given

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** What a future waits with, asked for again once it has been completed and cancelled: it says that it is done with,
  * and does not keep whoever asks waiting.
  */
class AwaitLockBehavior extends munit.FunSuite:

  /** A source that hands what listens to it to the test, which completes it by hand. */
  private class Handed extends Async.Source[Int]:
    val listener = new AtomicReference[Listener[Int] | Null](null)
    val listening = new CountDownLatch(1)
    def poll(k: Listener[Int]): Boolean = false
    def onComplete(k: Listener[Int]): Unit =
      listener.set(k)
      listening.countDown()
    def dropListener(k: Listener[Int]): Unit = ()

  // As the sources of a race do, where both come in at once for a future that is cancelled by what made them come
  // in: the first completes the wait, the cancel reaches the wait before the future has gone on from it, and the
  // second, which had not yet seen that the first was there, asks for the wait in turn.
  test("a wait that was completed and then cancelled turns away whoever asks for it next, and does not hold them") {
    Async.blocking:
      for round <- 1 to 5000 do
        val source = new Handed
        val future = Future(source.awaitResult)
        source.listening.await()
        val wait = source.listener.get().nn
        val lock = wait.lock.nn
        val acquired = lock.acquire()
        assert(acquired, s"a wait that nothing had come in for was not to be had, in round $round")
        wait.complete(1, source)
        future.cancel() // before the future has gone on, if this thread is the quicker, which it mostly is
        val asked = new CountDownLatch(1)
        val had = new AtomicReference[java.lang.Boolean | Null](null)
        val asking = new Thread(() =>
          had.set(lock.acquire())
          asked.countDown()
        )
        asking.setDaemon(true)
        asking.start()
        val answered = asked.await(10, TimeUnit.SECONDS)
        assert(
          answered,
          s"whoever asked next for a wait that was done was held, in round $round"
        )
        assertEquals(had.get(), java.lang.Boolean.FALSE, s"round $round")
        future.awaitResult
  }
