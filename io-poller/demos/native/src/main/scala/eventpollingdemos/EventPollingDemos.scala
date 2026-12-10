package eventpollingdemos

import gears.async.Async
import gears.async.io.Io
import gears.async.io.eventpolling.EventPollingBackend
import gears.io.demos.{DemoBackends, DemoCommands, DemoRunner}

import scala.scalanative.meta.LinktimeInfo

/** Gears I/O demos over the Scala Native backend (`DemoCommands`), invoked via
  * `sbt "ioPollerDemosNative/run <command>"`. Selects the OS event queue at link time (`epoll` on Linux, `kqueue` on
  * macOS/FreeBSD), exposed as both `eventpolling` (default) and the platform-specific queue name. Supports all demo
  * capabilities.
  */
object EventPollingDemos {
  private object Runner extends DemoRunner[EventPollingBackend.Interface] {
    val backend: EventPollingBackend.type = EventPollingBackend
    def run[T](program: Io[EventPollingBackend.Interface] ?=> Async.Spawn ?=> T): T =
      Io.run(using backend)(program)
  }

  /** Name of the OS event queue selected at link time (`"epoll"` on Linux, `"kqueue"` elsewhere). */
  val queue: String = if LinktimeInfo.isLinux then "epoll" else "kqueue"

  val backends: DemoBackends = DemoBackends(Seq("eventpolling" -> Runner, queue -> Runner), default = "eventpolling")

  def main(args: Array[String]): Unit = DemoCommands(backends).main(args)
}
