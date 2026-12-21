package gears.async.io
package node

import gears.async.Async
import gears.async.Future
import gears.async.GearsCancellationException
import gears.async.io.node.base.Deadlines
import gears.async.io.node.base.NodeSource
import gears.async.io.node.host.NodeErr
import gears.async.io.node.internal.NodeGlobals
import gears.async.io.shareable.HandleOwner

import scala.scalajs.js
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

/** `Io` instance for a single `Io.run` session on the Node.js backend, owning all handles opened during the run via
  * `owner` and closing any remaining ones when the run ends.
  */
private[node] final class NodeRun extends Io[NodeOps.type] {
  val backend: NodeBackend.type = NodeBackend
  val ops: NodeOps.type = NodeOps

  private[node] val owner: HandleOwner = new HandleOwner

  private[io] def performWithin(op: NodeOp, timeoutMillis: Long)(using Async): Unit =
    NodeLoop.perform(op, timeoutMillis, owner)

  /** Gives Node's event loop a turn, so a computation that yields as it goes lets timers, I/O and signals be served.
    * Throws a cancellation if the caller is cancelled before or during the turn.
    */
  override def `yield`()(using Async): Unit =
    Future
      .withResolver[Unit] { resolver =>
        val turn = NodeGlobals.setImmediate(() => resolver.resolve(()))
        resolver.onCancel { () =>
          NodeGlobals.clearImmediate(turn)
          resolver.rejectAsCancelled()
        }
      }
      .link()
      .await

  /** Closes all handles still open at the end of this run. */
  private[node] def end(): Unit = owner.closeAll()
}

/** Shared Node.js event-loop driver for all `NodeRun` sessions.
  *
  * Dispatches operations via `BackendOp.performOn`, multiplexes all deadlines onto a single Node timer (`timers`), and
  * periodically yields to the event loop when consecutive operations complete without suspending (`spendTurn`).
  */
private[node] object NodeLoop {

  /** Executes `op` with `timeoutMillis` on behalf of the run identified by `owner`. */
  def perform(op: NodeOp, timeoutMillis: Long, owner: HandleOwner)(using async: Async): Unit = {
    if async.group.isCancelled then throw new GearsCancellationException()
    try
      op.performWith {
        op.setTimeout(timeoutMillis)
        try {
          // Until the op first suspends, the event source's owner of handles is this run's: the op takes it then.
          timers.performing(owner)
          op.performOn(timers)
        } catch case js.JavaScriptException(error) => throw NodeErr.io(error)
        finally op.clearTimeout()
      }
    // An op that ended without waiting, completed or refused, has left the event loop no turn: it is counted.
    finally if !op.suspendedPerformer then spendTurn()
  }

  // ---- The one timer

  /** Singleton `NodeSource` holding all timers and deadlines for the backend (timers, op timeouts, FIFO poll delays).
    */
  val timers: NodeSource.type = NodeSource
  timers.rearm = () => rearm()

  /** Maximum single `setTimeout` delay in milliseconds (delays exceeding `2^31 - 1` overflow and fire immediately in
    * Node.js).
    */
  private inline val LongestWait = 1L << 30

  /** Maximum number of due timers fired per tick before yielding a turn to Node's event loop. */
  private inline val TimerBudget = 32

  private var timeout: js.UndefOr[js.timers.SetTimeoutHandle] = js.undefined
  private var immediate: js.UndefOr[js.Dynamic] = js.undefined

  /** Target deadline currently armed on Node's `setTimeout`, if active. */
  private var armedFor = 0L

  private def armed: Boolean = timeout.isDefined || immediate.isDefined

  private def disarm(): Unit = {
    timeout.foreach(js.timers.clearTimeout(_))
    immediate.foreach(NodeGlobals.clearImmediate(_))
    timeout = js.undefined
    immediate = js.undefined
  }

  private val fire: js.Function0[Unit] = () => {
    timeout = js.undefined
    immediate = js.undefined
    val now = System.nanoTime()
    var budget = TimerBudget
    while budget > 0 do {
      val timer = timers.nextReadyTimer(now)
      if timer == null then budget = 0
      else {
        timer.timerWakeup(now)
        budget -= 1
      }
    }
    // What a timer's waiter did as it fired may have armed the timer already.
    if !armed && !timers.isEmpty then arm(timers.peekNextDeadline())
  }

  /** Arms a single Node `setTimeout` for `deadline` (clamped to `LongestWait`). Because Node's millisecond timer may
    * fire slightly early relative to `System.nanoTime`, firing re-arms if nothing is due yet. Already-due deadlines are
    * deferred to the next turn rather than firing synchronously. Even very distant deadlines arm a timer so Node does
    * not exit the process prematurely while a program is still waiting.
    */
  private def arm(deadline: Long): Unit = {
    armedFor = deadline
    val left = if deadline == Deadlines.Never then Deadlines.Never else deadline - System.nanoTime()
    if left <= 0 then immediate = NodeGlobals.setImmediate(fire)
    else timeout = js.timers.setTimeout(math.min((left + 999_999L) / 1_000_000L, LongestWait).toDouble)(fire())
  }

  /** Updates Node's timer when the heap's earliest deadline changes or becomes empty. An existing earlier timer is left
    * in place (at worst firing early as a no-op); the timer is cleared only when the heap is empty so it does not keep
    * the Node process alive.
    */
  private def rearm(): Unit =
    if timers.isEmpty then disarm()
    else {
      val next = timers.peekNextDeadline()
      if !armed then arm(next)
      else if next < armedFor then {
        disarm()
        arm(next)
      }
    }

  // ---- Turns

  private inline val TurnBudget = 256
  private var spent = 0

  /** Yields to Node's event loop once every `TurnBudget` non-suspending operations so futures whose operations always
    * complete immediately (e.g., reads at EOF or errors on closed handles) cannot starve timers or socket callbacks.
    *
    * Uses a global counter rather than resetting on every event-loop turn because registering a per-turn callback added
    * significant overhead on hot paths (~5,000 instructions per TCP echo round trip vs a tenth of that with periodic
    * yielding every 256 ops).
    */
  private def spendTurn(): Unit = {
    spent += 1
    if spent >= TurnBudget then {
      spent = 0
      js.await(new js.Promise[Unit]((resolve, _) => NodeGlobals.setImmediate(() => resolve(()): Unit): Unit))
    }
  }
}
