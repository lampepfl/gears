import gears.async.*
import gears.async.default.given

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import scala.util.Failure
import scala.util.Success
import scala.util.Try

/** What a wait that blocks its thread, as those of `Async.blocking` do, makes of the thread being interrupted. */
class InterruptedWaitBehavior extends munit.FunSuite {

  /** Runs `body` on a thread of its own, interrupts that while it waits, and then does `after`. The outcome, and
    * whether the thread was still known to be interrupted.
    */
  private def interrupted[T](body: Async.Spawn ?=> T)(after: () => Unit): (Try[T], Boolean) = {
    val outcome = AtomicReference[(Try[T], Boolean)]()
    val thread = Thread { () =>
      val result =
        try Success(Async.blocking(body))
        catch case e: Throwable => Failure(e)
      outcome.set((result, Thread.interrupted()))
    }
    thread.setDaemon(true)
    thread.start()
    Thread.sleep(100)
    thread.interrupt()
    Thread.sleep(100)
    after()
    thread.join(5000)
    val had = outcome.get()
    assert(had != null, "it was still waiting after 5 seconds")
    had
  }

  test("a wait is ended by an interrupt, and one that is uninterruptible is not") {
    val never = Future.Promise[Int]()
    val (ended, _) = interrupted(never.asFuture.await)(() => ())
    assert(ended.failed.toOption.exists(_.isInstanceOf[InterruptedException]), ended.toString)

    val later = Future.Promise[Int]()
    val outcome = interrupted(uninterruptible(later.asFuture.await))(() => later.complete(Success(1)))
    assertEquals(outcome, (Success(1), true))
  }

  test("a group whose thread is interrupted waits for its futures all the same") {
    val go = Future.Promise[Unit]()
    val done = AtomicBoolean(false)
    val seen = AtomicBoolean(false)
    val (outcome, _) = interrupted {
      try
        Async.group {
          val began = Future.Promise[Unit]()
          Future {
            uninterruptible {
              began.complete(Success(()))
              go.asFuture.await
              done.set(true)
            }
          }
          began.asFuture.await
        }
      finally seen.set(done.get())
    }(() => go.complete(Success(())))
    assert(seen.get(), s"the group ended before its future: $outcome")
  }

  test("a wait that was ended by an interrupt takes nothing that comes later") {
    val channel = UnboundedChannel[Int]()
    val (ended, _) = interrupted(channel.read())(() => ())
    assert(ended.failed.toOption.exists(_.isInstanceOf[InterruptedException]), ended.toString)
    channel.sendImmediately(1)
    val next = channel.readSource.poll()
    assertEquals(next, Some(Right(1)))
  }
}
