package gears.async.io
package poller

import gears.async.Async
import gears.async.io.eventpolling.EventPollingBackend
import gears.async.io.eventpolling.EventPollingOps
import gears.async.io.shareable.Starvation
import gears.async.io.shareable.WorkpoolScheduler

import scala.scalanative.meta.LinktimeInfo

/** Platform test configuration on Scala Native, selecting `EventPollingBackend` (`epoll` on Linux, `kqueue`
  * elsewhere).
  */
object PollerPlatform {
  val name = if LinktimeInfo.isLinux then "epoll" else "kqueue"

  val backend: EventPollingBackend.type = EventPollingBackend

  /** All Scala Native backends for tests that run against every backend. */
  val all: List[(String, Backend { type Interface = EventPollingOps.type })] = List(
    s"over $name" -> EventPollingBackend
  )

  def runOn[T](workers: Int, onStarvation: Starvation.Handler)(
      program: Io[EventPollingOps.type] ?=> Async.Spawn ?=> T
  ): T = EventPollingBackend.runOn(workers, onStarvation)(program)

  def scheduler(workers: Int, onStarvation: Starvation.Handler): WorkpoolScheduler[EventPollingOps.type] =
    EventPollingBackend.scheduler(workers, onStarvation)

  val failsOnStarvation = true
}
