package gears.async.io
package bench

import gears.async.io.node.NodeBackend

import scala.scalajs.js

/** Benchmark entry point for the Node.js backend (`CapBench` CLI args read from `process.argv.slice(2)`; `--workers` is
  * accepted and ignored). Link with `ioCapBenchJS/fullLinkJS` and run via `node <linked>/main.js <args>`. Scenarios
  * requiring pipes, blocking ops, or Unix datagrams are skipped.
  */
object BenchMain {
  def main(args: Array[String]): Unit = {
    val process = js.Dynamic.global.process
    val arguments = process.argv.asInstanceOf[js.Array[String]].toArray.drop(2)
    val rest = arguments.grouped(2).filter(_(0) != "--backend").flatten.toArray
    val (_, _, parsed) = CapBench.parse(rest)
    val running = js.async {
      Io.run(using NodeBackend)(io ?=> CapBench.run(io, parsed))
    }
    val failed: js.Function1[Any, Unit] = failure => {
      js.Dynamic.global.console.error(failure.asInstanceOf[js.Any])
      process.exit(1): Unit
    }
    running.`catch`(failed): Unit
  }
}
