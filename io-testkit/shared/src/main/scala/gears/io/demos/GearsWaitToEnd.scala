package gears.io.demos

import gears.async.Async
import gears.async.Future
import gears.async.io.Interface
import gears.async.io.Io
import gears.async.io.testkit.HostThreads

/** Waits until its process is told to end, printing `ready` once it has started and `unwound` as it is cancelled. Run
  * by `TerminationContract`. `how` says what the program is doing when the process is told to end:
  *   - `await`: waiting on a plain await.
  *   - `busy`: computing for two seconds, then waiting. It prints `computed` in between.
  *   - `yields`: computing without end, yielding as it goes.
  *   - `stuck`: waiting where gears cannot cancel it.
  */
object GearsWaitToEnd {
  def run(how: String)(using io: Io[Interface], async: Async.Spawn): Unit =
    try {
      println("ready")
      // Keeps Node's event loop from running empty while the program awaits, which would end the process.
      Future(io.sleep(600000))
      how match {
        case "await" => never()
        case "busy"  =>
          val until = System.nanoTime() + 2000000000L
          while System.nanoTime() < until do ()
          println("computed")
          never()
        case "yields" => while true do io.`yield`()
        case "stuck"  => HostThreads.waitForever()
        case other    =>
          throw new IllegalArgumentException(s"Unknown way to wait `$other`; try await, busy, yields, stuck")
      }
      println("went on")
    } finally println("unwound")

  // A plain await that nothing completes: it ends only if the program itself is cancelled.
  private def never()(using Async): Unit = Future.Promise[Unit]().asFuture.await
}
