package gears.async.io.nio

import gears.async.io.shareable.PoolSource
import gears.async.io.shareable.ReadinessOp
import gears.async.io.shareable.TimerHeap.TimerOp

import java.io.IOException
import java.nio.channels.CancelledKeyException
import java.nio.channels.ClosedSelectorException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.function.Consumer

/** JVM worker event source backed by a JDK `Selector`.
  *
  * Because `Selector` is level-triggered while `HandleReadiness` expects edge-like notifications, a direction's
  * interest bit is enabled when an operation begins waiting (`arm`) and cleared on the first report that finds no
  * waiter. Active channels stay armed without extra syscalls between waits, while idle ready channels fire at most once
  * instead of spinning forever.
  *
  * Because operations may be performed from threads other than this worker's thread, every method except
  * `waitForDeadline` is thread-safe.
  */
trait NioPoller extends PoolSource {

  /** Timer type including all NIO backend operations. */
  type Timer >: NioOp <: TimerOp

  /** Selectable channel handle type (excludes non-selectable handles like files). */
  type Handle = NioChannelHandle

  private val selector = Selector.open()

  /** Lock guarding the timer heap (see `BinaryTimerHeap.claimHeap`). Uses `ReentrantLock` because virtual threads
    * routinely register timers from their own threads and unmount cleanly when contending on a `ReentrantLock`.
    */
  private val heapLock = new java.util.concurrent.locks.ReentrantLock()

  protected final def claimHeap(): Unit = heapLock.lock()

  protected final def releaseHeap(): Unit = heapLock.unlock()

  /** Guards initial channel registration so concurrent `register` calls cannot overwrite existing interest ops. */
  private val registering = new Object

  @volatile private var closed = false

  /** Registers `handle`'s channel with this selector using zero interest ops; `arm` enables interest when an operation
    * waits.
    */
  override def startListening(handle: NioChannelHandle, read: Boolean): Unit =
    registering.synchronized {
      if handle.channel.keyFor(selector) == null then
        handle.registeredWith(this)
        handle.channel.register(selector, 0, handle): Unit
    }

  /** Enables interest ops for `handle` in the given direction and wakes the selector if the interest bit was newly
    * added (an in-progress `select` does not otherwise observe the change).
    */
  private[nio] def arm(handle: NioChannelHandle, read: Boolean): Unit = {
    val key = handle.channel.keyFor(selector)
    if key != null then
      val bits = handle.interest(read)
      // A cancelled key is a closing handle's, whose close fails whoever waits.
      try if (key.interestOpsOr(bits) & bits) != bits then selector.wakeup(): Unit
      catch case _: CancelledKeyException => ()
  }

  /** Clears the interest bit for the given direction while keeping the `SelectionKey` registered until the handle
    * closes.
    */
  override def stopListening(handle: NioChannelHandle, read: Boolean): Unit = {
    val key = handle.channel.keyFor(selector)
    if key != null then
      try key.interestOpsAnd(~handle.interest(read)): Unit
      catch case _: CancelledKeyException => ()
  }

  /** Queue of closed handles whose cancelled `SelectionKey`s have not yet been flushed from this selector. */
  private val closing = new java.util.concurrent.ConcurrentLinkedQueue[NioChannelHandle]

  /** Schedules flushing of a closed `handle`'s key on this poller's thread and notifies `handle.releasedBy`. Completes
    * immediately if this poller is already closed.
    */
  private[nio] def release(handle: NioChannelHandle): Unit = {
    closing.add(handle)
    if closed then releaseClosing() else wake()
  }

  private def releaseClosing(): Unit = {
    var handle = closing.poll()
    while handle != null do
      handle.releasedBy(this)
      handle = closing.poll()
  }

  /** Flushes cancelled keys for pending closed handles via a non-blocking `selectNow`, returning `true` if any were
    * pending. Because `selectNow` consumes any pending selector wakeup without indicating why it was sent, callers must
    * not sleep immediately afterward (see `waitForDeadline`) and must re-check tasks, timers, and newly closed handles.
    */
  private def finishCloses(): Boolean =
    if closing.isEmpty() then false
    else
      val closed = closing.toArray(new Array[NioChannelHandle](0))
      if !hasGivenUp then
        try selector.selectNow(dispatch): Unit
        catch
          case failure: IOException             => selectFailed(failure)
          case failure: ClosedSelectorException => ()
      closed.foreach { handle =>
        closing.remove(handle)
        handle.releasedBy(this)
      }
      true

  private val dispatch: Consumer[SelectionKey] = key => {
    val handle = key.attachment().asInstanceOf[NioChannelHandle]
    val ready =
      try key.readyOps()
      catch case _: CancelledKeyException => 0
    if (ready & NioPoller.ReadBits) != 0 then report(handle, key, read = true)
    if (ready & NioPoller.WriteBits) != 0 then report(handle, key, read = false)
  }

  /** Dispatches readiness for `handle` in the given direction. If no waiter was present, clears the interest bit and
    * re-arms it if a new waiter arrived concurrently (which may have seen the bit set and skipped waking the selector).
    */
  private def report(handle: NioChannelHandle, key: SelectionKey, read: Boolean): Unit = {
    val readiness = handle.readiness(read)
    val idle = !readiness.isWaitedOn
    readiness.report(this, ReadinessOp.Unknown)
    if idle then
      val bits = handle.interest(read)
      try
        key.interestOpsAnd(~bits): Unit
        if readiness.isWaitedOn && readiness.listenedBy(this) then key.interestOpsOr(bits): Unit
      catch case _: CancelledKeyException => ()
  }

  def wake(): Unit =
    if hasGivenUp then wakeWaiting()
    else if !closed then
      try selector.wakeup(): Unit
      catch case _: ClosedSelectorException => ()

  /** Abandons the failed selector and notifies the owner via `pollerFailed` (once). The worker keeps running tasks and
    * timers so the program can unwind, without reporting further handle readiness.
    */
  private def selectFailed(failure: Throwable): Unit = giveUp(new IOException(s"selector $id gave up", failure))

  protected def waitForDeadline(deadlineTask: Long): Unit =
    if !finishCloses() then waitOnSelector(deadlineTask)

  private def waitOnSelector(deadlineTask: Long): Unit = {
    val now = System.nanoTime()
    val timeout =
      if !isEmpty() then 0L
      else if deadlineTask >= 0 then Math.max(deadlineTask - now, 0)
      else -1L
    if hasGivenUp then waitWithoutQueue(timeout)
    else
      try
        if timeout == 0 then selector.selectNow(dispatch): Unit
        // A selector waits whole milliseconds: rounded up, so that a deadline is never met early.
        else if timeout > 0 then selector.select(dispatch, (timeout + 999_999L) / 1_000_000L): Unit
        else selector.select(dispatch): Unit
      catch
        case failure: IOException             => selectFailed(failure)
        case failure: ClosedSelectorException => if !closed then selectFailed(failure)
  }

  /** Closes the selector, removing all keys and completing any pending handle closes. */
  override def close(): Unit = {
    closed = true
    try selector.close()
    finally releaseClosing()
  }
}

object NioPoller {
  private inline val ReadBits = SelectionKey.OP_READ | SelectionKey.OP_ACCEPT
  private inline val WriteBits = SelectionKey.OP_WRITE | SelectionKey.OP_CONNECT
}
