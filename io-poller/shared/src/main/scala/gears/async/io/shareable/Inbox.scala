package gears.async.io.shareable

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** Task queue for a worker: tasks can be enqueued from any thread and are dequeued in FIFO order by the worker. When
  * the worker marks itself as having surplus work, an idle worker can steal half of the queued tasks at once.
  */
private[shareable] final class Inbox {
  private val tasks = new ConcurrentLinkedQueue[Runnable]

  /** Approximate number of tasks currently in (or being added to) the inbox, used to distinguish a single pending task
    * from a backlog.
    */
  private val queued = new AtomicInteger(0)

  /** Whether this worker has surplus tasks available for stealing; set when waking a thief and cleared once a turn
    * drains the backlog.
    */
  @volatile private var surplus = false

  def isEmpty: Boolean = tasks.isEmpty()

  def size: Int = queued.get()

  /** Thread-safe: appends `task` to the inbox and returns the number of tasks queued before it. */
  def add(task: Runnable): Int = {
    val before = queued.getAndIncrement()
    tasks.add(task)
    before
  }

  /** Dequeues the next task (for this worker or a thief), or returns `null` if empty. */
  def take(): Runnable | Null = {
    val task = tasks.poll()
    if task != null then queued.decrementAndGet()
    task
  }

  /** Removes `task` if it is still queued; returns `true` if removed. */
  def takeBack(task: Runnable): Boolean = {
    val removed = tasks.remove(task)
    if removed then queued.decrementAndGet()
    removed
  }

  /** Marks this inbox as having surplus tasks available for idle workers to steal. */
  def declareSurplus(): Unit = surplus = true

  /** Clears the surplus flag, preventing idle workers from stealing from this inbox. */
  def clearSurplus(): Unit = if surplus then surplus = false

  /** Number of tasks currently available for stealing, or `0` if this worker has not signaled surplus work. */
  def spare: Int = if surplus then queued.get() else 0

  /** Steals the oldest half of this inbox's tasks into `dest` if surplus work has been signaled.
    *
    * Called by an idle worker. Stealing half at once avoids the race where a thief stealing one task at a time loses
    * most of the batch to the victim worker, while gating on surplus ensures a merely awake worker does not steal work
    * another worker is about to run.
    *
    * @param dest
    *   the stealing worker's inbox, which receives the remaining stolen tasks.
    * @return
    *   one stolen task for the caller to run immediately, or `null` if nothing can be stolen.
    */
  def takeHalfInto(dest: Inbox): Runnable | Null =
    if !surplus then null
    else
      var more = (queued.get() + 1) / 2 - 1 // besides the first
      val first = take()
      if first != null then
        while more > 0 do
          val task = take()
          if task == null then more = 0
          else
            dest.add(task): Unit
            more -= 1
      first
}
