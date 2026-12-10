package gears.async.io
package bench

import gears.async.io.internal.ReactorRuns
import gears.async.io.internal.TakePolicy
import gears.async.io.kqueue.KqueueBackend

/** Scala Native `BenchMain` used by `Compare` in a worktree of the baseline branch (`async-io-backends`), taking
  * `--workers`.
  */
object BenchMain {
  def main(args: Array[String]): Unit = {
    val rest = args.grouped(2).filter(_(0) != "--backend").flatten.toArray
    val (workers, _, parsed) = CapBench.parse(rest)
    given KqueueBackend.type = KqueueBackend
    ReactorRuns.run(workers, TakePolicy.Affine)(io ?=> CapBench.run(io, parsed))
  }
}
