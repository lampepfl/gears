package gears.async.io.shareable

import gears.async.Cancellable
import gears.async.io.shareable.Poller

import TimerHeap.{TimerOp, TimerSource}

/** Consumer-side timer heap interface extending `TimerSource`: exposes polling for due timers (`nextReadyTimer`),
  * inspecting the earliest deadline (`peekNextDeadline`), and diagnostic state (`debugTimerState`).
  */
trait TimerHeap extends TimerSource {

  private[io] def debugTimerState(): String

  /** Removes and returns the next timer due by `now`, or `null` if none is due. A non-null result is guaranteed to have
    * succeeded `claimAtDeadline`; due timers that cannot be claimed are discarded.
    */
  def nextReadyTimer(now: Long): Timer | Null

  /** Returns the next deadline to wake for (possibly earlier than any actual due time if a timer was postponed), or
    * `-1` if the heap is empty.
    */
  def peekNextDeadline(): Long
}

object TimerHeap {

  /** Producer-side timer registration interface: allows adding, removing, and updating deadlines of `TimerOp`s without
    * exposing heap consumption (`nextReadyTimer`).
    */
  trait TimerSource {

    /** Timer type accepted by this source (for a worker, its backend's operations and scheduled runnables). */
    type Timer <: TimerOp

    /** Notifies the heap that `timerOp`'s deadline moved earlier. Postponed deadlines require no notification (see
      * `nextReadyTimer`).
      */
    def notifyDeadlineChange(timerOp: TimerOp): Unit
    def addTimer(timerOp: Timer): Unit

    /** Removes `timerOp` from the heap, returning `true` if it was present (guaranteeing it will not fire) or `false`
      * if it was not in the heap.
      */
    def removeTimer(timerOp: TimerOp): Boolean
  }

  /** Intrusive timer entry stored in a `TimerHeap`, ordered by `deadlineNow` and fired via `timerWakeup` once
    * `claimAtDeadline` succeeds.
    */
  trait TimerOp {

    /** Current deadline in `System.nanoTime()` nanoseconds (ignored when `hasDeadline` is `false`). May change while
      * queued: moving it earlier requires `TimerSource.notifyDeadlineChange`, whereas postponing it is handled lazily.
      */
    def deadlineNow: Long

    /** Called under the heap's lock when this timer becomes due. Returning `true` grants the heap the claim to fire
      * this timer; returning `false` causes the heap to discard it.
      */
    def claimAtDeadline(): Boolean

    /** Whether this timer has a deadline. If `false`, `deadlineNow` is ignored and the operation is not placed on the
      * heap (it completes only via its own completion source).
      */
    def hasDeadline: Boolean = true

    /** Fires the timer. Precondition: `claimAtDeadline` returned `true`. */
    def timerWakeup(actAfter: Long): Unit

    /** Index of this timer in the heap array, or `-1` if absent. Guarded by the heap lock (along with `heapKey`). */
    private[shareable] var heapIndex = -1

    /** Deadline key used to order this timer in the heap (`<= deadlineNow`, unless `notifyDeadlineChange` is pending).
      */
    private[shareable] var heapKey = 0L
  }

  /** Computes a deadline `nanos` from `System.nanoTime()`, saturating at `Long.MaxValue` so overflow cannot wrap to a
    * negative value and appear immediately due.
    */
  def deadlineAfter(nanos: Long): Long = {
    val now = System.nanoTime()
    val deadline = now + nanos
    if nanos > 0 && deadline < now then Long.MaxValue else deadline
  }
}

/** Intrusive binary min-heap of timers supporting `O(log n)` arbitrary removal and in-place re-keying without
  * per-timer allocations. Uses a custom implementation rather than `PriorityQueue` (which lacks `O(log n)` removal and
  * decrease-key) so each `TimerOp` tracks its own `heapIndex` and cached `heapKey` (ordered by `heapKey` rather than
  * reading `deadlineNow` live, since deadlines may change concurrently).
  *
  * Subclasses are notified when the earliest deadline moves earlier (`earliestChanged`) or when a removal empties the
  * heap (`emptied`)—for example, waking a worker's poller or rescheduling Node's timer.
  */
abstract class BinaryTimerHeap extends TimerHeap {

  /** Acquires/releases mutual exclusion for a single heap operation, chosen by the platform. Critical sections are
    * short, never block, and never re-enter. Most operations come from the worker's own thread, with occasional
    * cross-thread access (migrated futures removing timers, starvation monitoring, or external
    * scheduling/cancellation). Platforms choose the lowest-overhead uncontended primitive (e.g., a lock on the JVM, a
    * spin flag on Scala Native).
    */
  protected def claimHeap(): Unit

  /** @see [[claimHeap]] */
  protected def releaseHeap(): Unit

  // ===============================================

  private inline def editing[T](inline edit: T): T = {
    claimHeap()
    try edit
    finally releaseHeap()
  }

  /** Called outside the heap lock when a new earliest deadline is added or the earliest deadline moves earlier. */
  protected def earliestChanged(): Unit

  /** Called outside the heap lock when a removal empties the heap. No-op unless the waiter needs to cancel an active
    * timer.
    */
  protected def emptied(): Unit = ()

  private var heap = new Array[TimerOp](16)
  private var size = 0

  /** Returns `true` if the heap contains at least one timer. */
  final def hasTimers: Boolean = editing(size > 0)

  private def place(timerOp: TimerOp, index: Int): Unit = {
    heap(index) = timerOp
    timerOp.heapIndex = index
  }

  private def siftUp(timerOp: TimerOp, start: Int): Unit = {
    var index = start
    var moving = index > 0
    while moving do
      val parent = (index - 1) / 2
      if timerOp.heapKey < heap(parent).heapKey then
        place(heap(parent), index)
        index = parent
        moving = index > 0
      else moving = false
    place(timerOp, index)
  }

  private def siftDown(timerOp: TimerOp, start: Int): Unit = {
    var index = start
    var moving = true
    while moving do
      val left = 2 * index + 1
      if left >= size then moving = false
      else
        val right = left + 1
        val child = if right < size && heap(right).heapKey < heap(left).heapKey then right else left
        if heap(child).heapKey < timerOp.heapKey then
          place(heap(child), index)
          index = child
        else moving = false
    place(timerOp, index)
  }

  private def takeAt(index: Int): Unit = {
    heap(index).heapIndex = -1
    size -= 1
    val last = heap(size)
    heap(size) = null
    if index < size then
      siftDown(last, index)
      if last.heapIndex == index then siftUp(last, index)
  }

  private def holds(timerOp: TimerOp): Boolean = {
    val index = timerOp.heapIndex
    index >= 0 && index < size && (heap(index) eq timerOp)
  }

  private def rekey(timerOp: TimerOp): Unit = {
    val previous = timerOp.heapKey
    timerOp.heapKey = timerOp.deadlineNow
    if timerOp.heapKey < previous then siftUp(timerOp, timerOp.heapIndex)
    else siftDown(timerOp, timerOp.heapIndex)
  }

  /** Lazily re-sifts timers whose deadlines were postponed once their old `heapKey` reaches the root. */
  final def nextReadyTimer(now: Long): Timer | Null = editing {
    var next: Timer | Null = null
    var looking = true
    while looking do
      var head: TimerOp | Null = null
      if size == 0 || { head = heap(0); head }.heapKey > now then looking = false
      else if head.deadlineNow > now then rekey(head)
      else
        takeAt(0)
        if head.claimAtDeadline() then
          next = head.asInstanceOf[Timer] // only what `addTimer` took is in the heap
          looking = false
    next
  }

  final def peekNextDeadline(): Long = editing {
    if size > 0 then heap(0).heapKey else -1
  }

  private[io] final def debugTimerState(): String = editing {
    heap.iterator.take(size).mkString("[", ", ", "]")
  }

  /** Inserts `timerOp` into the heap, notifying `earliestChanged` only if it becomes the new earliest deadline. */
  final def addTimer(timerOp: Timer): Unit = {
    if !timerOp.hasDeadline then throw new IllegalArgumentException("Only an op with a deadline goes on the heap")
    val isNext = editing {
      if size == heap.length then heap = java.util.Arrays.copyOf(heap, 2 * size)
      timerOp.heapKey = timerOp.deadlineNow
      size += 1
      siftUp(timerOp, size - 1)
      heap(0) eq timerOp
    }
    if isNext then earliestChanged()
  }

  /** Removes `timerOp` without waking the worker (at worst the worker wakes spuriously for a removed timer).
    *
    * Fast-paths without acquiring the lock when `heapIndex < 0` (e.g., for a timer that already fired and was removed
    * before resuming the performer). If a stale non-negative index is observed, it is re-checked under the lock.
    */
  final override def removeTimer(timerOp: TimerOp): Boolean =
    if timerOp.heapIndex < 0 then false
    else
      var empty = false
      val held = editing {
        val held = holds(timerOp)
        if held then
          takeAt(timerOp.heapIndex)
          empty = size == 0
        held
      }
      if empty then emptied()
      held

  final def notifyDeadlineChange(timerOp: TimerOp): Unit = {
    val isNext = editing {
      val held = holds(timerOp)
      if held then rekey(timerOp)
      held && (heap(0) eq timerOp)
    }
    if isNext then earliestChanged()
  }
}

/** Worker timer heap integrated with a `Poller`, waking the poller whenever the earliest deadline moves earlier. */
abstract class TimerHeapImpl extends BinaryTimerHeap with Poller {
  protected final def earliestChanged(): Unit = wake()
}
