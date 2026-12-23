import gears.async.*
import gears.async.default.given

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** How tapir's suite stood still, with each thread stopped where it was, and none of it left to which thread is the
  * quicker: one round decides it. Nothing of the library's is changed for it: the wait's listener is wrapped by a
  * source of the test's, which the race is waited on through.
  */
class StagedLockBehavior extends munit.FunSuite:

  /** A source that hands what listens to it to the test, which completes it by hand. */
  private class Handed extends Async.Source[Int]:
    val listener = new AtomicReference[Listener[Int] | Null](null)
    val listening = new CountDownLatch(1)
    def poll(k: Listener[Int]): Boolean = false
    def onComplete(k: Listener[Int]): Unit =
      listener.set(k)
      listening.countDown()
    def dropListener(k: Listener[Int]): Unit = ()

  /** `of`, listened to through a listener whose lock is that of the one that listens, but for this: `stopped`, as it
    * asks for the lock, first says that it has come to it (`arrived`) and waits to be let on (`go`). In a race that is
    * after the source has seen that the race is not won, and before it asks for the wait's lock. The one that listens
    * is kept (`waiting`), for the test to cancel.
    */
  private class Staging(of: Async.Source[Int]) extends Async.Source[Int]:
    val waiting = new AtomicReference[Listener[Int] | Null](null)
    val stopped = new AtomicReference[Thread | Null](null)
    val arrived = new CountDownLatch(1)
    val go = new CountDownLatch(1)

    private def staged(k: Listener[Int]): Listener[Int] =
      waiting.set(k)
      val inner = k.lock.nn
      new Listener[Int]:
        val lock: Listener.ListenerLock | Null = new Listener.ListenerLock:
          val selfNumber = inner.selfNumber
          def acquire(): Boolean =
            if Thread.currentThread() eq stopped.get() then
              arrived.countDown()
              go.await()
            inner.acquire()
          def release(): Unit = inner.release()
        def complete(data: Int, source: Async.Source[Int]): Unit = k.complete(data, source)

    def poll(k: Listener[Int]): Boolean = false
    def onComplete(k: Listener[Int]): Unit = of.onComplete(staged(k))
    def dropListener(k: Listener[Int]): Unit = ()

  test("a source of a race that reaches a wait's lock after the wait was completed and cancelled is turned away") {
    Async.blocking:
      val first = new Handed
      val second = new Handed
      val staging = Staging(Async.race(first, second))
      val future = Future(staging.awaitResult)
      first.listening.await()
      second.listening.await()
      val winning = first.listener.get().nn
      val losing = second.listener.get().nn
      // The wait itself, which the group it is in cancels when the group is: here the test does, as the group would.
      val waiting = staging.waiting.get().nn.asInstanceOf[Cancellable]
      try
        // 1. The first source has the wait's lock.
        val acquired = winning.lock.nn.acquire()
        assert(acquired, "a wait that nothing had come in for was not to be had")

        // 2. The second source sees the race not yet won, and comes to the wait's lock, where it is stopped.
        val asked = new CountDownLatch(1)
        val had = new AtomicReference[java.lang.Boolean | Null](null)
        val asking = new Thread(() =>
          had.set(losing.lock.nn.acquire())
          asked.countDown()
        )
        asking.setDaemon(true)
        staging.stopped.set(asking)
        asking.start()
        val arrived = staging.arrived.await(10, TimeUnit.SECONDS)
        assert(arrived, "the second source did not come to the wait's lock")

        // 3. The first source completes the wait and lets the lock go.
        winning.complete(1, first)

        // 4. The wait is cancelled, as by the group that the same cancel reached the sources through.
        waiting.cancel()

        // 5. The second source goes on to the lock: it is to be turned away, and not held.
        staging.go.countDown()
        val answered = asked.await(10, TimeUnit.SECONDS)
        assert(answered, "the second source was held for good at the wait's lock")
        assertEquals(had.get(), java.lang.Boolean.FALSE)
        assertEquals(future.awaitResult, scala.util.Success(1))
      finally staging.go.countDown()
  }
