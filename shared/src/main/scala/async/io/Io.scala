package gears.async.io

import _root_.gears.async.Async
import _root_.gears.async.AsyncOperations

/** Extends `AsyncOperations` with capabilities to perform (`perform`) async operations (`Op`) defined by its backend's
  * (`backend`) interface.
  *
  * An `Io` is a capability. It's lifetime is defined by the program that it is handed to.
  *
  * The type parameter `I` names the interface of the `ops` field. Use-sites are recommended to request the narrowest
  * interface needed for the specific operation, e.g. `Io[Interface]` provides deadline timers, `Io[IpStreams]` TCP
  * sockets, and `Io[RegularFiles]` provides filesystem access. Multiple capability traits can be combined, e.g.
  * `Io[IpStreams & RegularFiles]`
  */
trait Io[+I <: Interface] extends AsyncOperations {

  /** The backend whose ops this performs. */
  val backend: Backend { type Interface <: I }

  /** The backend's ops, which build what this performs and name its kinds of handle: `io.ops.read(handle, buf)`, an
    * `io.ops.Connection`.
    */
  val ops: I

  type Op = ops.Op

  /** Performs `op`, possibly suspending the caller until it is done. While performing, the op is in-use, and can not be
    * performed in parallel with itself. While an op is performing, its inputs belong to the op and must not be used.
    *
    * `perform` returns when the op finishes, or throws its failure, or `CancellationException` if the caller is
    * cancelled first. After `perform` exits, the op is no longer in-use: any inputs claimed by the op are now the
    * caller's again.
    *
    * An op marked `Repeatable` may be performed again once it has returned; any other op only once.
    */
  final def perform(op: Op)(using Async): Unit = performWithin(op, Backend.NoTimeout)

  /** Performs `op` as the other `perform` does, and throws `java.util.concurrent.TimeoutException` if it is not done
    * `timeout` after it began: never sooner, and to the millisecond. A cancelled or timed-out op has stopped, and an op
    * that waits for its handle before touching anything (a read, a write, an accept, a receive, a send) has then done
    * nothing: no bytes taken, none written, nothing accepted, so a read that timed out is a wait that gave up, not a
    * connection lost, and is how a read is given a timeout, with no timer to race it against. An op that opens leaves
    * its slot empty and nothing open. One already running elsewhere when it is stopped, a blocking op, a file's or a
    * name lookup, finishes, its outcome dropped unless it had already written it (see each op). A timer whose own time
    * is longer times out the same way; a zero `timeout` gives the op until the next turn of the caller's worker.
    */
  final def perform(op: Op, timeout: scala.concurrent.duration.FiniteDuration)(using Async): Unit = {
    require(timeout.length >= 0, s"A time limit is not negative: $timeout")
    val nanos = timeout.toNanos
    val millis = nanos / 1_000_000L + (if nanos % 1_000_000L == 0 then 0 else 1) // rounded up, never sooner
    performWithin(op, millis)
  }

  /** Performs `op` with a time limit of `timeoutMillis`, none if it is negative: what each backend's `Io` does. */
  private[io] def performWithin(op: Op, timeoutMillis: Long)(using Async): Unit

  /** A hint that `body` is best run on one thread: the calling future is kept on the worker it is on for as long as
    * `body` runs, whatever it waits for meanwhile. For the stretches of a future that work with handles, which are
    * cheapest used from the one thread that listens for them. Outside any such scope a backend is free to move a
    * future between its workers whenever it waits, and one that does offers the future to a worker with nothing to do
    * as `body` ends: so what a future computes between its stretches of I/O can run wherever there is room. Moving has
    * a cost, a wake-up each way on a backend with a pool of workers, so the hint pays where that work is well above
    * it, some tens of microseconds. A scope inside another changes nothing.
    *
    * A backend with no workers to choose between runs `body` as it is, which is the default.
    */
  def pinned[T](body: Async ?=> T)(using Async): T = body

  /** Sleeps on a timer op of the backend's. */
  override def sleep(millis: Long)(using Async): Unit = {
    require(
      millis >= 0 && millis <= Interface.MaxTimerMillis,
      s"A sleep of $millis ms is out of a timer's range"
    )
    perform(ops.timer(millis))
  }
}

object Io {

  /** Creates an `Io` from a `backend`, and provides it to `program`, which defines the lifetime of the `Io`. The result
    * or failure of `program` is passed on to the caller.
    *
    * When the program returns or fails:
    *   - ops still in progress are cancelled, immediately;
    *   - handles the program opened and did not close are closed.
    *
    * Each handle is owned by the `Io` that opened it. Using a handle with a different `Io` fails with an
    * `IllegalArgumentException`.
    *
    * An op that uses no handle, such as a timer, is not owned by any `Io`. It can be performed with one `Io` and later
    * with another, but not with two at the same time: the second fails with an `IllegalStateException`.
    */
  def run[T](using backend: Backend)(program: Io[backend.Interface] ?=> Async.Spawn ?=> T): T =
    backend.run(program)
}
