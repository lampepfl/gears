package gears.async.io
package posix

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import scala.scalanative.unsafe.*

/** Checks how the watcher handles watches that change while it is inside `select`. */
class FifoWatcherSuite extends munit.FunSuite {

  test("a watch added during `select` is not removed by that `select`'s result") {
    val looking = new CountDownLatch(1)
    val mayEnd = new CountDownLatch(1)
    @volatile var looks = 0
    // The first `select` of the descriptor reports bytes, and returns when the test says. Later ones report EOF.
    val watcher = new FifoWatcher((fds, count, ready) => {
      for i <- 0 until count do ready(i) = 0
      if count == 1 then
        Thread.sleep(1)
        0
      else
        looks += 1
        if looks == 1 then
          looking.countDown()
          mayEnd.await(10, TimeUnit.SECONDS)
          ready(1) = FifoSelect.Ended + 1
        else ready(1) = FifoSelect.Ended
        1
    })
    val owner = new Object
    val told = new CountDownLatch(1)
    watcher.watch(1000, owner, () => ())
    val begun = looking.await(10, TimeUnit.SECONDS)
    assert(begun, "the watcher calls select")
    // The bytes have been read meanwhile, and the next read waits for EOF, which only the watcher sees.
    watcher.watch(1000, owner, () => told.countDown())
    mayEnd.countDown()
    val ended = told.await(5, TimeUnit.SECONDS)
    assert(ended, "the waiting read is told of EOF")
  }
}
