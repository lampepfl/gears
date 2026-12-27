package gears.async.io
package poller

import gears.async.io.shareable.AbstractBaseHandle
import gears.async.io.shareable.AbstractFilePooledReadOp
import gears.async.io.shareable.FilePosition
import gears.async.io.shareable.HandleOwner
import gears.async.io.shareable.HandleState
import gears.async.io.shareable.LendingPool

import java.nio.ByteBuffer

/** Checks that a pooled file read returns its buffer to the pool when the read fails. */
class FilePooledReadSuite extends munit.FunSuite {

  private final class TestFile extends AbstractBaseHandle(new HandleOwner), FilePosition {
    open()
    def cleanup()(using ClosePermit): Boolean =
      assert(compareAndSetState(HandleState.ClosingState, HandleState.ClosedState))
      true
  }

  private final class TestPool extends LendingPool(16, 1) {
    var freed = 0
    protected def allocate(): ByteBuffer = ByteBuffer.allocate(bufferSize)
    protected def free(): Unit = freed += 1
  }

  /** A read that runs `meanwhile` and then reads three bytes. */
  private final class TestRead(file: TestFile, pool: LendingPool, meanwhile: () => Unit)
      extends AbstractFilePooledReadOp[TestFile](file, pool, Slot[Received]()),
        HeldOnOwnKind[TestRead] {
    protected def readAt(file: TestFile, buf: ByteBuffer, offset: Long): Int =
      meanwhile()
      buf.position(3)
      3
    def performWork(): Unit = work()
  }

  test("a read returns its buffer to the pool when the file is closed during it") {
    val file = new TestFile
    val pool = new TestPool
    val read = new TestRead(file, pool, () => file.requestClose(): Unit)
    intercept[ClosedChannelException](read.performWork())
    assertEquals(pool.available, 1)
    pool.close()
    assertEquals(pool.freed, 1)
  }

  test("a read that fails returns its buffer to the pool, once") {
    val file = new TestFile
    val pool = new TestPool
    val read = new TestRead(file, pool, () => throw new java.io.IOException("not read"))
    intercept[java.io.IOException](read.performWork())
    assertEquals(pool.available, 1)
  }
}
