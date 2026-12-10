package nodedemos

import gears.async.Async
import gears.async.io.Io
import gears.async.io.node.{NodeBackend, NodeOps}
import gears.io.demos.{DemoBackends, DemoCommands, DemoRunner}

import scala.scalajs.js

/** Gears I/O demos over the Node.js backend (`DemoCommands`), linked with `sbt ioPollerDemosJS/fastLinkJS` and run with
  * `node <linked>/main.js <command>`. Demos requiring blocking ops, pipes, or Unix datagram sockets fail with an
  * unsupported-capability error since the Node.js backend lacks them.
  */
object NodeDemos {
  private object Runner extends DemoRunner[NodeOps.type] {
    def run[T](program: Io[NodeOps.type] ?=> Async.Spawn ?=> T): T =
      Io.run(using NodeBackend)(program)
  }

  val backends: DemoBackends = DemoBackends(Seq("node" -> Runner), default = "node")

  /** Entry point reading CLI arguments from `process.argv.slice(2)` and running `DemoCommands` inside `js.async`. On
    * rejection, exits with code 1 after the command has printed its error.
    */
  def main(args: Array[String]): Unit = {
    val process = js.Dynamic.global.process
    val arguments = process.argv.asInstanceOf[js.Array[String]].toArray.drop(2)
    val running = js.async {
      DemoCommands(backends).main(arguments)
    }
    val failed: js.Function1[Any, Unit] = _ => process.exit(1): Unit
    running.`catch`(failed): Unit
  }
}
