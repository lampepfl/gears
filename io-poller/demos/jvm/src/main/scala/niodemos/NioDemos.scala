package niodemos

import gears.async.Async
import gears.async.io.Io
import gears.async.io.nio.{NioBackend, NioOps, NioPoolBackend}
import gears.io.demos.{DemoBackends, DemoCommands, DemoRunner}

/** Gears I/O demos over the JVM backends (`DemoCommands`), invoked via `sbt "ioPollerDemosJVM/run <command>"`. Uses
  * `NioBackend` (JDK virtual threads) by default, or `NioPoolBackend` with `--backend nio-pool`. Demos requiring FIFOs
  * or Unix datagram sockets fail with an unsupported-capability error since the JDK lacks them.
  */
object NioDemos {
  private object OnThreads extends DemoRunner[NioOps.type] {
    def run[T](program: Io[NioOps.type] ?=> Async.Spawn ?=> T): T = Io.run(using NioBackend)(program)
  }

  private object OnPool extends DemoRunner[NioOps.type] {
    def run[T](program: Io[NioOps.type] ?=> Async.Spawn ?=> T): T = Io.run(using NioPoolBackend)(program)
  }

  val backends: DemoBackends = DemoBackends(Seq("nio" -> OnThreads, "nio-pool" -> OnPool), default = "nio")

  def main(args: Array[String]): Unit = DemoCommands(backends).main(args)
}
