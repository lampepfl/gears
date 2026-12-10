package gears.async.io
package eventpolling

import gears.async.Async

import scala.scalanative.meta.LinktimeInfo

/** Scala Native backend built on the OS event queue (`kqueue` on macOS/FreeBSD, `epoll` on Linux).
  *
  * Programs run on a worker pool (`EventPollingScheduler`) where each worker owns a task inbox, timer heap, and
  * platform `EventPoller` (selected at link time via `scheduler`). Operations run on the calling worker (which holds
  * any timeout):
  *
  *   - Readiness operations (stream reads/writes, accepts, connects, datagram sends/receives) are attempted
  *     immediately; if not ready, they wait on the worker monitoring that handle, which retries the work when ready and
  *     resumes the performer. Streams allow one read and one write at a time; accepts and datagram operations queue in
  *     FIFO order (see `HandleReadiness`).
  *   - Blocking operations (user blocking code, file I/O, DNS lookups) run off-thread on `BlockingPool` (or in place
  *     after worker handoff) and complete back on the performer's worker (see `WorkOffThread`).
  *   - Immediate operations (opening listeners, datagram sockets, pipes, or FIFOs; shutting down connections) execute
  *     synchronously when performed.
  */
object EventPollingBackend extends Backend {
  type Interface = EventPollingOps.type

  def pool(bufferSize: Int, buffers: Int): BufferPool = new NativePool(bufferSize, buffers)

  /** Runs `program` on a pool with one worker per processor and shuts the pool down afterward. Runs under the pool's
    * root group: a fatal worker error cancels it and is rethrown once the program unwinds.
    */
  private[io] def run[T](program: Io[Interface] ?=> Async.Spawn ?=> T): T =
    runOn(Runtime.getRuntime.availableProcessors, shareable.Starvation.printWarning)(program)

  /** Like `run`, with an explicit `workers` count and starvation report handler `onStarvation`. */
  private[io] def runOn[T](workers: Int, onStarvation: shareable.Starvation.Handler)(
      program: Io[Interface] ?=> Async.Spawn ?=> T
  ): T = {
    posix.FileLimit.raised: Unit // a shell's limit on open descriptors is far below what a server's sockets need
    shareable.PoolRun(scheduler(workers, onStarvation))(program)
  }

  /** Creates the platform scheduler (`EpollScheduler` on Linux, `KqueueScheduler` elsewhere), resolved at link time so
    * the unused platform's syscalls are not linked.
    */
  private[io] def scheduler(workers: Int, onStarvation: shareable.Starvation.Handler): EventPollingScheduler =
    if LinktimeInfo.isLinux then new epoll.EpollScheduler(workers, onStarvation)
    else new kqueue.KqueueScheduler(workers, onStarvation)
}
