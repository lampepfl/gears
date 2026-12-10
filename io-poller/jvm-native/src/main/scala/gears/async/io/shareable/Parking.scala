package gears.async.io.shareable

import gears.async.Async
import gears.async.CompletionGroup

/** Platform-specific helper for suspending an operation performer until an `Async.Source` completes. On JVM and Scala
  * Native this delegates directly to `Async.await`.
  */
private[io] object Parking {

  /** Suspends until `source` completes, or throws if the performer's completion group is cancelled. */
  inline def parkOn[T](source: Async.Source[T])(using async: Async): T = async.await(source)

  /** Uncancellably suspends until `source` completes, ignoring cancellation of the performer's completion group. */
  inline def parkUncancelled[T](source: Async.Source[T])(using async: Async): T =
    async.withGroup(CompletionGroup.Unlinked).await(source)
}
