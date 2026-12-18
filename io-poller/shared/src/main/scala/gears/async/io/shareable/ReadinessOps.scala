package gears.async.io.shareable

import gears.async.Async
import gears.async.io.ClosedChannelException
import gears.async.io.Received
import gears.async.io.Slot
import gears.async.io.shareable.TimerHeapOp.Outcome

import java.nio.ByteBuffer
import scala.util.Failure
import scala.util.control.NonFatal

/** Mixin for an operation driven by handle readiness: attempted immediately by the performer and, if not ready, retried
  * by the worker whose event source reports readiness. Defined as a trait so both repeatable operations (e.g., reads,
  * accepts) and single-use operations (e.g., connects) can share it.
  *
  * Its `Source` matches the handle's `Source` type, so operations register their timeout on the same event source
  * listening for the handle.
  */
trait ReadyWaiting extends AbstractTimerHeapOp, TimeoutOnWake, ReadinessOp {

  /** Event source type listening for this operation's handle and tracking its timeout. */
  type Source <: EventSource

  /** Performs one non-blocking attempt while holding a work claim on the handle. Returns a non-negative transfer count
    * (including `0` at EOF) or `Moved.Blocked` if the handle was not ready.
    */
  protected def attempt(): Moved

  /** Whether this operation waits for read readiness (`true`) or write readiness (`false`). */
  protected def isRead: Boolean

  final def handleClosing(): Unit =
    if claimAtReady() then completeFromReady(Failure(new ClosedChannelException()))

  final def failReady(failure: Throwable): Unit = completeFromReady(Failure(failure))

  final def readyWakeup(): Readiness =
    var moved = Readiness.SettledOtherwise
    val result: Outcome | Null =
      try
        if cancelledDuringWork then TimerHeapOp.CancelledSentinel
        else
          // Without claiming the handle's work: whoever claimed the op for its handle keeps a close away.
          val did = attempt()
          if did.isBlocked then null
          else
            moved = Readiness.of(did)
            WorkpoolScheduler.SuccessUnit
      catch
        case NonFatal(ex) =>
          moved = Readiness.SettledOtherwise
          Failure(ex)
        case fatal: Throwable =>
          // As in `timerWakeup`: an op left claimed would keep its performer waiting for ever.
          completeFromReady(Failure(fatal))
          throw fatal
    if result == null then Readiness.Blocked
    else
      completeFromReady(result)
      moved

  /** Attempts the operation immediately (the fast path) or waits for readiness, handle close, timeout, or cancellation.
    * If the handle has no listener yet, `self` becomes its listener; whichever worker listens for the handle retries
    * the work on readiness and resumes the performer on that worker. For queued handles, an operation arriving while
    * other waiters are pending joins the queue without attempting work first.
    */
  protected final def performWhenReadyOn(handle: ReadinessHandle { type Source = ReadyWaiting.this.Source })(
      self: Source
  )(using Async): Unit =
    self.handleOwner.check(handle)
    val readiness = handle.readiness(isRead)
    var waiting = false
    var done = false
    while !done && !waiting do
      val tick = readiness.tick
      handle.claimWork()
      try
        // A handle known to be drained is not tried: its listener reports it when there is something again.
        val tried = !readiness.waitsWithoutTrying(tick)
        if tried && !attempt().isBlocked then done = true
        else
          expose()
          val listening = readiness.registerWaiter(this, tick, tried, self)
          if listening != null then // else it may be ready for all the handle knows: again
            val listener = listening.nn
            waiting = true
            try
              // Register on the listener's heap (not the performer's) so one thread handles both readiness and
              // timeouts; otherwise a timeout could fire and be lost while the listener holds and releases a claim.
              if hasDeadline then holdTimerOn(listener)
            catch
              case failure: Throwable =>
                readiness.clearWaiter(this): Unit
                throw failure
      finally handle.releaseWork()
    if waiting then
      try parkUntilSettled()
      finally readiness.clearWaiter(this): Unit
}

/** Repeatable `ReadyWaiting` operation bound to the handle `waitsOn`. */
abstract class AbstractReadinessOp[H <: ReadinessHandle](protected val waitsOn: H)
    extends RepeatableAbstractTimerHeapOp,
      ReadyWaiting {
  type Source = waitsOn.Source

  /** Performs this operation on `waitsOn` via `performWhenReadyOn`, attempting it immediately or waiting for readiness
    * on `self` (or `waitsOn`'s existing listener). Satisfies `BackendOp.Readiness.performWhenReady`.
    */
  final def performWhenReady(self: Source)(using Async): Unit = performWhenReadyOn(waitsOn)(self)
}

/** Base class for non-blocking stream read operations. */
abstract class AbstractStreamReadOp[H <: BaseReadableHandle & ReadinessHandle](handle: H)
    extends AbstractReadinessOp[H](handle) {

  /** Non-blocking read into `buf`; returns bytes read, `Moved.EndOfStream`, or `Moved.Blocked`. */
  protected def readHandle(handle: H, buf: ByteBuffer): Moved

  /** Non-blocking scattering read into `bufs` in order; returns bytes read, `Moved.EndOfStream`, or `Moved.Blocked`. */
  protected def readvHandle(handle: H, bufs: Array[ByteBuffer]): Moved

  protected final def isRead: Boolean = true
}

/** Stream read into a single writable `buf` (which must have remaining space on entry). */
abstract class AbstractReadOp[H <: BaseReadableHandle & ReadinessHandle](handle: H, buf: ByteBuffer)
    extends AbstractStreamReadOp[H](handle) {
  if buf.isReadOnly() then throw new IllegalArgumentException("A read needs a buffer it can write to")

  override def onEntry(): Unit =
    super.onEntry()
    if !buf.hasRemaining() then throw new IllegalArgumentException("A read needs a buffer with room")

  protected final def attempt(): Moved = readHandle(handle, buf)
}

/** Scattering stream read filling `bufs` in order. */
abstract class AbstractScatterReadOp[H <: BaseReadableHandle & ReadinessHandle](
    handle: H,
    bufs: Array[ByteBuffer]
) extends AbstractStreamReadOp[H](handle) {
  if bufs.isEmpty then throw new IllegalArgumentException("A scattering read needs a buffer")
  if bufs.exists(_.isReadOnly()) then
    throw new IllegalArgumentException("A scattering read needs buffers it can write to")

  override def onEntry(): Unit =
    super.onEntry()
    if !bufs.exists(_.hasRemaining()) then
      throw new IllegalArgumentException("A scattering read needs a buffer with room")

  protected final def attempt(): Moved = readvHandle(handle, bufs)
}

/** Stream read into a buffer leased from `pool`, delivered via `into` as a `Received`. Leases a buffer for each attempt
  * and returns it immediately if the attempt blocks, so waiting reads hold no pooled buffers; fails if the pool has no
  * free buffer when an attempt runs.
  */
abstract class AbstractPooledReadOp[H <: BaseReadableHandle & ReadinessHandle](
    handle: H,
    pool: LendingPool,
    into: Slot[Received]
) extends AbstractStreamReadOp[H](handle) {

  override def onEntry(): Unit =
    super.onEntry()
    if !into.isEmpty then throw new IllegalArgumentException("A pooled read needs an empty slot")

  protected final def attempt(): Moved =
    val buf = pool.take()
    val read =
      try readHandle(handle, buf)
      catch
        case failure: Throwable =>
          pool.give(buf)
          throw failure
    if read.isBlocked then
      pool.give(buf)
      Moved.Blocked
    else
      buf.flip() // at the end of the stream nothing was read, and the limit is 0
      into.set(pool.received(buf))
      read
}

/** Base class for non-blocking stream write operations. */
abstract class AbstractStreamWriteOp[H <: BaseWritableHandle & ReadinessHandle](handle: H)
    extends AbstractReadinessOp[H](handle) {

  /** Non-blocking write from `buf`; returns bytes written or `Moved.Blocked`. */
  protected def writeHandle(handle: H, buf: ByteBuffer): Moved

  /** Non-blocking gathering write from `bufs` in order; returns bytes written or `Moved.Blocked`. */
  protected def writevHandle(handle: H, bufs: Array[ByteBuffer]): Moved

  protected final def isRead: Boolean = false
}

/** Stream write draining a single `buf`. */
abstract class AbstractWriteOp[H <: BaseWritableHandle & ReadinessHandle](
    handle: H,
    buf: ByteBuffer
) extends AbstractStreamWriteOp[H](handle) {

  /** Completes immediately with `0` bytes moved if `buf` has no remaining bytes. */
  protected final def attempt(): Moved = if buf.hasRemaining() then writeHandle(handle, buf) else Moved(0)
}

/** Gathering stream write draining `bufs` in order. */
abstract class AbstractGatherWriteOp[H <: BaseWritableHandle & ReadinessHandle](
    handle: H,
    bufs: Array[ByteBuffer]
) extends AbstractStreamWriteOp[H](handle) {

  protected final def attempt(): Moved = if bufs.exists(_.hasRemaining()) then writevHandle(handle, bufs) else Moved(0)
}
