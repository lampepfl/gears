package gears.async.io.shareable

import gears.async.Async
import gears.async.Cancellable
import gears.async.GearsCancellationException
import gears.async.Listener

import scala.scalajs.js
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

/** Platform-specific helper for suspending an operation performer until an `Async.Source` completes. On Scala.js,
  * awaits a `js.Promise` directly via `js.await` (suspending and resuming the same JSPI stack) rather than
  * `Async.await`, which spawns a fresh stack per resumption in `JsAsyncScheduler.execute` (~33% slower on UDP round
  * trips).
  */
private[io] object Parking {
  private object Cancelled

  private var parkedCount = 0

  /** Single wait combining an `Async.Source` listener and a `Cancellable` registered with the performer's group. Both
    * resolve the same `js.Promise`, so whichever arrives first (result or cancellation) wins. Uses a sequential
    * `hashCode` to avoid populating JS's WeakMap-backed identity hash table on every wait.
    */
  private final class Parked[T](source: Async.Source[T]) extends Listener[T], Cancellable {
    val promise: js.Promise[Any] = Promises.make()
    private val number = { parkedCount += 1; parkedCount }

    override def hashCode(): Int = number

    val lock: Listener.ListenerLock | Null = null

    def complete(item: T, from: Async.Source[T]): Unit = Promises.resolve(promise, item)

    def cancel(): Unit = {
      source.dropListener(this)
      Promises.resolve(promise, Cancelled)
    }
  }

  /** Suspends via `js.await` until `source` completes, or throws if the performer's group is cancelled. */
  def parkOn[T](source: Async.Source[T])(using async: Async): T = {
    val group = async.group
    if group.isCancelled then throw new GearsCancellationException()
    val parked = new Parked[T](source)
    val onCancel: Cancellable = parked
    onCancel.link(group)
    val got =
      try {
        source.onComplete(parked)
        js.await(parked.promise)
      } finally onCancel.unlink()
    if got.asInstanceOf[AnyRef] eq Cancelled then throw new GearsCancellationException() else got.asInstanceOf[T]
  }

  /** Uncancellably suspends via `js.await` until `source` completes, ignoring group cancellation. */
  def parkUncancelled[T](source: Async.Source[T])(using Async): T = {
    val parked = new Parked[T](source)
    source.onComplete(parked)
    js.await(parked.promise).asInstanceOf[T]
  }
}
