package gears.async

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import scala.util.Try

/** What cannot be reached from outside the library, reached by standing in for a part of it: a support whose resuming
  * fails, and an `Async` whose wait is a listener of the test's. They are of this package so that they can be those
  * things; nothing of the library's is changed for them.
  */
class DoubledBehavior extends munit.FunSuite:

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

  /** The JVM's support, but that resuming fails while `failing` is set. */
  private object Failing extends AsyncSupport:
    val failing = new AtomicBoolean(false)
    type Scheduler = VThreadScheduler.type
    type Label[R] = VThreadSupport.Label[R]
    type Suspension[-T, +R] = VThreadSupport.Suspension[T, R]
    def boundary[R](body: Label[R] ?=> R): R = VThreadSupport.boundary(body)
    def suspend[T, R](body: Suspension[T, R] => R)(using Label[R]): T = VThreadSupport.suspend(body)
    override private[async] def resumeAsync[T, R](suspension: Suspension[T, R])(arg: T)(using s: Scheduler): Unit =
      if failing.get() then throw new IllegalStateException("resuming failed, as the test had it do")
      VThreadSupport.resumeAsync(suspension)(arg)
    override private[async] def scheduleBoundary(body: Label[Unit] ?=> Unit)(using s: Scheduler): Unit =
      VThreadSupport.scheduleBoundary(body)

  /** A source that hands what listens to it to the test, which completes it by hand. */
  private class Handed extends Async.Source[Int]:
    val listener = new AtomicReference[Listener[Int] | Null](null)
    val listening = new CountDownLatch(1)
    def poll(k: Listener[Int]): Boolean = false
    def onComplete(k: Listener[Int]): Unit =
      listener.set(k)
      listening.countDown()
    def dropListener(k: Listener[Int]): Unit = ()

  test("a wait whose future could not be resumed does not keep its lock") {
    val checked = new CountDownLatch(1)
    val thrown = new AtomicReference[Throwable | Null](null)
    val free = new AtomicReference[java.lang.Boolean | Null](null)
    // The future is never resumed, so the scope it is in never ends: it is on a thread that is left behind.
    val scope = new Thread(() =>
      given Failing.type = Failing
      given Failing.Scheduler = VThreadScheduler
      Async.blocking:
        val source = new Handed
        Future(source.awaitResult)
        source.listening.await()
        val wait = source.listener.get().nn
        val lock = wait.lock.nn
        if lock.acquire() then
          Failing.failing.set(true)
          try wait.complete(1, source)
          catch case e: Throwable => thrown.set(e)
          finally Failing.failing.set(false)
          free.set(elsewhere(lock.acquire(): Unit))
        checked.countDown()
        new CountDownLatch(1).await() // not into the end of the scope, which waits for the future
    )
    scope.setDaemon(true)
    scope.start()
    assert(checked.await(30, TimeUnit.SECONDS), "the wait was not come to")
    assert(thrown.get().isInstanceOf[IllegalStateException], s"resuming did not fail as it was to: ${thrown.get()}")
    assertEquals(free.get(), java.lang.Boolean.TRUE, "the lock was kept by a wait whose future could not be resumed")
  }
