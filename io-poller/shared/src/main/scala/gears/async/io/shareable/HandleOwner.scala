package gears.async.io
package shareable

/** Tracks ownership of all open handles belonging to a single `Io.run` session. Each pool creates one `HandleOwner` and
  * assigns it to every handle opened during the run. When the run ends, `closeAll` closes any handles left open so none
  * outlive the run.
  *
  * Operations also verify handle ownership against this owner at runtime: path-dependent `Io#Handle` types prevent
  * cross-run handle misuse for generic code, but code working directly with a concrete backend shares a single ops
  * object across runs, making a runtime check necessary.
  */
final class HandleOwner {
  private val open: java.util.Set[AbstractBaseHandle] =
    java.util.concurrent.ConcurrentHashMap.newKeySet[AbstractBaseHandle]()

  private[shareable] def opened(handle: AbstractBaseHandle): Unit = open.add(handle): Unit

  private[shareable] def closed(handle: AbstractBaseHandle): Unit = open.remove(handle): Unit

  /** Throws an exception if `handle` does not belong to this run. */
  inline def check(handle: BaseHandle): Unit =
    if handle.owner ne this then throw HandleOwner.foreign(handle)

  /** Closes all remaining open handles when the pool shuts down after the program finishes. Any handle that escaped the
    * run appears closed to subsequent operations.
    */
  def closeAll(): Unit =
    open.toArray(new Array[AbstractBaseHandle](0)).foreach { handle =>
      try handle.requestClose(): Unit
      catch case _: java.io.IOException | _: IllegalStateException => () // closed meanwhile
    }
}

object HandleOwner {
  private def foreign(handle: BaseHandle): IllegalArgumentException =
    new IllegalArgumentException(s"A handle of another run can't be used in this one: $handle")
}
