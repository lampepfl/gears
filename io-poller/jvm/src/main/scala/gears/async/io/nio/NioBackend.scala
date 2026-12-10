package gears.async.io
package nio

import gears.async.Async

/** JVM backend built on JDK NIO channels, selectors, and virtual threads scheduled by the JDK.
  *
  * Futures run as virtual threads on the JDK's scheduler alongside a pool of I/O workers (`NioScheduler`), each owning
  * a `Selector`, timer heap, and task inbox. Operations are attempted immediately on the caller's thread; if an
  * operation must wait, a worker handles readiness notifications or timeouts and wakes the future. Uses only public JDK
  * APIs.
  *
  * Waiting operations incur two thread wake-ups (the I/O worker and then the virtual thread on the JDK scheduler).
  * Programs sensitive to that handoff latency can use `NioPoolBackend`, which runs woken futures directly on the I/O
  * worker's thread.
  */
object NioBackend extends Backend {
  type Interface = NioOps.type

  def pool(bufferSize: Int, buffers: Int): BufferPool = new DirectPool(bufferSize, buffers)

  /** Runs `program` alongside a pool with one worker per processor and shuts the pool down afterward. The program runs
    * under the pool's root group: a fatal worker error cancels it and is rethrown once the program unwinds.
    */
  private[io] def run[T](program: Io[Interface] ?=> Async.Spawn ?=> T): T =
    runOn(Runtime.getRuntime.availableProcessors, shareable.Starvation.printWarning)(program)

  /** Like `run`, with an explicit `workers` count and starvation report handler `onStarvation`. */
  private[io] def runOn[T](workers: Int, onStarvation: shareable.Starvation.Handler)(
      program: Io[Interface] ?=> Async.Spawn ?=> T
  ): T = shareable.PoolRun(new NioThreadsScheduler(workers, onStarvation))(program)
}

/** JVM backend that mounts virtual threads directly onto the pool's own worker threads instead of the JDK scheduler.
  * Uses the same operations and handles as `NioBackend`, but futures woken by a worker continue directly on that
  * worker's thread without a thread handoff, and stalled workers are detected and relieved (see `Starvation`).
  *
  * Because custom virtual-thread schedulers are internal to the JDK, programs using this backend require
  * `--add-opens java.base/java.lang=ALL-UNNAMED` and fail fast on startup without it.
  */
object NioPoolBackend extends Backend {
  type Interface = NioOps.type

  def pool(bufferSize: Int, buffers: Int): BufferPool = new DirectPool(bufferSize, buffers)

  /** Runs `program` on a pool with one worker per processor and shuts the pool down afterward. */
  private[io] def run[T](program: Io[Interface] ?=> Async.Spawn ?=> T): T =
    runOn(Runtime.getRuntime.availableProcessors, shareable.Starvation.printWarning)(program)

  /** Like `run`, with an explicit `workers` count and starvation report handler `onStarvation`. */
  private[io] def runOn[T](workers: Int, onStarvation: shareable.Starvation.Handler)(
      program: Io[Interface] ?=> Async.Spawn ?=> T
  ): T = {
    VirtualCarriers.check()
    shareable.PoolRun(new NioPoolScheduler(workers, onStarvation))(program)
  }
}
