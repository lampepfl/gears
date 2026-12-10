package gears.async.io
package poller

import gears.async.Async
import gears.async.io.nio.NioOps
import gears.async.io.nio.NioPoolBackend
import gears.async.io.nio.NioPoolScheduler
import gears.async.io.shareable.Starvation
import gears.async.io.shareable.WorkpoolScheduler

/** Platform test configuration on the JVM, selecting `NioPoolBackend` for shared pool tests. */
object PollerPlatform {
  val name = "nio-pool"

  val backend: NioPoolBackend.type = NioPoolBackend

  /** All JVM backends (`NioBackend` and `NioPoolBackend`) for tests that run against every backend. */
  val all: List[(String, Backend { type Interface = NioOps.type })] =
    List("on the JDK's threads" -> gears.async.io.nio.NioBackend, "on the pool" -> NioPoolBackend)

  def runOn[T](workers: Int, onStarvation: Starvation.Handler)(
      program: Io[NioOps.type] ?=> Async.Spawn ?=> T
  ): T = NioPoolBackend.runOn(workers, onStarvation)(program)

  def scheduler(workers: Int, onStarvation: Starvation.Handler): WorkpoolScheduler[NioOps.type] =
    new NioPoolScheduler(workers, onStarvation)

  /** Disabled on the JVM because class loading and JIT compilation can transiently stall workers past the threshold. */
  val failsOnStarvation = false
}
