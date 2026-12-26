package gears.async.io
package eventpolling

import gears.async.io.shareable.HandleOwner
import gears.async.io.shareable.TimerHeap.TimerOp

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Checks closing a poller while another thread wakes it. */
class EventPollerCloseSuite extends munit.FunSuite {

  /** A poller without a queue, whose wake-ups start and finish when the test says. */
  private final class Queueless extends EventPoller {
    val triggering = new CountDownLatch(1)
    val mayEnd = new CountDownLatch(1)
    @volatile var queueClosed = false
    @volatile var triggeredClosed = false
    @volatile var triggers = 0
    protected def trigger(): Unit =
      triggers += 1
      triggering.countDown()
      mayEnd.await(10, TimeUnit.SECONDS)
      if queueClosed then triggeredClosed = true
    protected def closeQueue(): Unit = queueClosed = true
    protected def queueName: String = "none"
    protected def id: Int = 0
    protected def isEmpty(): Boolean = true
    protected def watch(fd: Int, before: Int, after: Int, certain: Boolean): Unit = ()
    protected def lookNow(): Int = 0
    protected def waitFor(timeout: Long): Int = 0
    protected def report(index: Int): Unit = ()
    type Timer = TimerOp
    def addTimer(op: TimerOp): Unit = ()
    def removeTimer(op: TimerOp): Boolean = false
    def notifyDeadlineChange(op: TimerOp): Unit = ()
    protected def makeSchedule(nanos: Long, body: Runnable) = throw new UnsupportedOperationException
    val handleOwner = new HandleOwner
  }

  test("a poller's queue is not closed while another thread is waking it") {
    val poller = new Queueless
    val waking = new Thread(() => poller.wake())
    waking.start()
    val begun = poller.triggering.await(10, TimeUnit.SECONDS)
    assert(begun, "the wake-up begins")
    val closing = new Thread(() => poller.close())
    closing.start()
    Thread.sleep(100) // enough time for `close` to go wrong
    val closedMeanwhile = poller.queueClosed
    poller.mayEnd.countDown()
    waking.join(10000)
    closing.join(10000)
    assert(!closedMeanwhile, "closed while it was being woken")
    assert(!poller.triggeredClosed)
    assert(poller.queueClosed, "it is closed afterwards")
    poller.wake()
    assertEquals(poller.triggers, 1, "a closed poller is not woken")
  }
}
