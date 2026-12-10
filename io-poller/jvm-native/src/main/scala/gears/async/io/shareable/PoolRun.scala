package gears.async.io.shareable

import gears.async.Async
import gears.async.AsyncSupport
import gears.async.io.Interface
import gears.async.io.Io
import gears.async.io.shareable.WorkpoolScheduler.AsyncOp
import gears.async.io.shareable.WorkpoolScheduler.ReentrantOp

/** Runner for multithreaded pool backends (JVM and Scala Native; kept separate from `WorkpoolScheduler` because
  * Scala.js cannot block a calling thread).
  */
object PoolRun {

  /** Executes `program` as a future on `pool` under `pool.rootGroup`, blocks the calling thread until completion, and
    * shuts down `pool` afterward. If any worker encounters a fatal error, `rootGroup` is cancelled and the error is
    * rethrown once the program unwinds.
    */
  def apply[I <: Interface { type Op <: AsyncOp & ReentrantOp }, T](pool: WorkpoolScheduler[I])(
      program: Io[I] ?=> Async.Spawn ?=> T
  ): T = {
    given poolSupport: (AsyncSupport { type Scheduler = pool.Scheduler }) = pool
    given poolScheduler: pool.Scheduler = pool
    try
      val outcome = Async.blocking({
        Async.withNewCompletionGroup(pool.rootGroup)(gears.async.Future(program(using pool)).awaitResult)
      })
      val fatal = pool.fatalFailure
      if fatal != null then throw fatal
      outcome.get
    finally pool.shutdown()
  }
}
