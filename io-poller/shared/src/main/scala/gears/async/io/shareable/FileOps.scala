package gears.async.io
package shareable

import java.nio.ByteBuffer

/** Tracks the current stream offset for file handles used via `ByteStreams.read` and `ByteStreams.write`. Stream reads
  * and writes advance `streamPosition` by the number of bytes transferred; positional operations leave it unchanged.
  */
trait FilePosition extends BaseHandle {
  @volatile var streamPosition: Long = 0L
}

/** Base class for blocking operations on an open file, executed off worker threads (`WorkOffThread`). In-flight
  * syscalls are not interrupted: on cancellation or timeout, the operation waits for the active call to return (since
  * it still holds the caller's buffer) and discards its result. The call runs with a work claim on the file, so closed
  * files reject it and close waits for it; if the file begins closing while the call is in progress, the operation
  * fails regardless of the call's result (see `RegularFiles`).
  */
abstract class AbstractFileOp[F <: BaseHandle](file: F) extends RepeatableAbstractTimerHeapOp, WorkOffThread {

  /** Executes the underlying blocking system call while holding a work claim on the file. */
  protected def call(): Unit

  protected final def interruptible: Boolean = false
  protected final def waits: Boolean = true
  override protected final def worksOn: BaseHandle = file

  protected final def work(): Unit =
    file.claimWork()
    try
      try
        call()
        if file.getState != HandleState.OpenState then throw new ClosedChannelException()
      finally file.releaseWork()
    catch
      case failure: Throwable =>
        // Whoever runs the work delivers or discards its result only on success, so a failure discards it here.
        discard()
        throw failure
}

/** Reads from a file into the first buffer in `bufs` with remaining space, starting at `start` (advancing across
  * repeated performances) or at the file's `streamPosition` when `start` is negative. Completes after reading at least
  * one byte, or zero bytes at EOF. The buffer's position advances only after the operation is claimed for the read.
  */
abstract class AbstractFileReadOp[F <: FilePosition](file: F, bufs: Array[ByteBuffer], start: Long)
    extends AbstractFileOp[F](file) {
  Checks.checkBuffers(bufs)
  Checks.checkFillable(bufs)

  /** Reads from `file` at `offset` into `buf` (advancing its position). Returns bytes read, or `0` at EOF. May block.
    */
  protected def readAt(file: F, buf: ByteBuffer, offset: Long): Int

  private var offset = start
  private var filling: ByteBuffer | Null = null
  private var read = 0

  override def onEntry(): Unit =
    super.onEntry()
    if !Checks.anyRemaining(bufs) then
      throw (if bufs.length == 1 then Checks.bufferFull(bufs(0)) else Checks.buffersFull(bufs))

  protected final def call(): Unit =
    val buf = bufs.find(_.hasRemaining()).get
    filling = buf
    // Through a view of its own: the caller's buffer is as it was until `commit`.
    read = readAt(file, buf.duplicate(), if start < 0 then file.streamPosition else offset)

  protected final def commit(): Unit =
    val buf = filling.nn
    buf.position(buf.position() + read)
    if start < 0 then file.streamPosition += read else offset += read
}

/** Writes the first buffer in `bufs` with remaining bytes to a file at `start` (or at `streamPosition` if `start` is
  * negative), writing at least one byte or zero if no bytes remain.
  */
abstract class AbstractFileWriteOp[F <: FilePosition](file: F, bufs: Array[ByteBuffer], start: Long)
    extends AbstractFileOp[F](file) {
  Checks.checkBuffers(bufs)

  /** Writes from `buf` (advancing its position) to `file` at `offset`. Returns bytes written. May block. */
  protected def writeAt(file: F, buf: ByteBuffer, offset: Long): Int

  private var offset = start
  private var draining: ByteBuffer | Null = null
  private var written = 0

  protected final def call(): Unit =
    draining = bufs.find(_.hasRemaining()).orNull
    written = 0
    val buf = draining
    if buf != null then written = writeAt(file, buf.duplicate(), if start < 0 then file.streamPosition else offset)

  protected final def commit(): Unit =
    val buf = draining
    if buf != null then
      buf.position(buf.position() + written)
      if start < 0 then file.streamPosition += written else offset += written
}

/** Stream read from a file into a buffer leased from `pool`, delivered through `into` as a `Received`. */
abstract class AbstractFilePooledReadOp[F <: FilePosition](file: F, pool: LendingPool, into: Slot[Received])
    extends AbstractFileOp[F](file) {

  /** Same contract as `AbstractFileReadOp.readAt`. */
  protected def readAt(file: F, buf: ByteBuffer, offset: Long): Int

  private var filled: ByteBuffer | Null = null
  private var read = 0

  override def onEntry(): Unit =
    super.onEntry()
    Checks.checkEmpty(into)

  protected final def call(): Unit =
    val buf = pool.take()
    try read = readAt(file, buf, file.streamPosition)
    catch
      case failure: Throwable =>
        pool.give(buf)
        throw failure
    filled = buf

  protected final def commit(): Unit =
    val buf = filled.nn
    filled = null
    buf.flip() // at the end of the file nothing was read, and the limit is 0
    into.set(pool.received(buf))
    file.streamPosition += read

  override protected def discard(): Unit =
    val buf = filled
    filled = null
    if buf != null then pool.give(buf)
}

/** Flushes written file data to the storage device (`RegularFiles.sync`). */
abstract class AbstractFileSyncOp[F <: BaseHandle](file: F) extends AbstractFileOp[F](file) {

  /** Flushes `file`'s written bytes to the underlying storage device. May block. */
  protected def sync(file: F): Unit

  protected final def call(): Unit = sync(file)
  protected final def commit(): Unit = ()
}

/** Opens a regular file (blocking off-thread) and stores its handle in `into` once claimed. If cancelled or timed out
  * before completing, closes the newly opened handle instead of leaking it. Single-use.
  */
abstract class AbstractOpenFileOp[F <: BaseHandle](path: String, write: Boolean, into: Slot[F])
    extends SingleUseAbstractTimerHeapOp,
      WorkOffThread {
  Checks.checkPath(path)

  /** Opens the regular file at `path` (writable if `write`) and constructs a handle owned by `owner`, or throws on
    * failure. May block. The caller opens the returned handle via `handle.open()`.
    */
  protected def openFile(path: String, write: Boolean, owner: HandleOwner): F

  private var opened: F | Null = null

  override def onEntry(): Unit =
    super.onEntry()
    Checks.checkEmpty(into)

  protected final def interruptible: Boolean = false
  protected final def waits: Boolean = true
  protected final def work(): Unit =
    val made = openFile(path, write, owner)
    made.open()
    opened = made
  protected final def commit(): Unit = into.set(opened.nn)
  override protected def discard(): Unit = opened.nn.requestClose(): Unit
}
