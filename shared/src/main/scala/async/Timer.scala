package gears.async

import gears.async.Listener

import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import scala.annotation.tailrec
import scala.collection.mutable
import scala.concurrent.TimeoutException
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

import AsyncOperations.sleep
import Future.Promise

/** Timer exposes a steady [[Async.Source]] of ticks that happens every `tickDuration` milliseconds. Note that the timer
  * does not start ticking until `start` is called (which is a blocking operation, until the timer is cancelled).
  *
  * You might want to manually `cancel` the timer, so that it gets garbage collected (before the enclosing [[Async]]
  * scope ends).
  */
class Timer(tickDuration: Duration) extends Cancellable {
  enum TimerEvent:
    case Tick
    case Cancelled

  // Written with the source's monitor held, as its listeners are.
  @volatile private var isCancelled = false

  // Its listeners, and whether the timer is cancelled, are guarded by its monitor, and no listener is told with it
  // held: a listener that is told may ask for other locks, and for the monitors of other sources.
  private object Source extends Async.OriginalSource[this.TimerEvent] {
    private val listeners = mutable.Set[Listener[TimerEvent]]()

    /** Removes and returns every listener. Takes the monitor itself, which is reentrant, so that it is safe whether or
      * not the caller already holds it.
      */
    private def taken(): List[Listener[TimerEvent]] = synchronized:
      val all = listeners.toList
      listeners.clear()
      all

    def tick(): Unit =
      val told = synchronized(taken())
      told.foreach(_.completeNow(TimerEvent.Tick, this))

    def cancelled(): Unit =
      val told = synchronized {
        isCancelled = true
        taken()
      }
      told.foreach(_.completeNow(TimerEvent.Cancelled, this))

    override def poll(k: Listener[TimerEvent]): Boolean =
      if isCancelled then
        k.completeNow(TimerEvent.Cancelled, this): Unit
        true // told, or gone: either way it is not one to be kept
      else false // subscribing to a timer always takes you to the next tick
    override def onComplete(k: Listener[TimerEvent]): Unit =
      val late = synchronized {
        if isCancelled then true
        else
          listeners += k
          false
      }
      if late then k.completeNow(TimerEvent.Cancelled, this): Unit
    override def dropListener(k: Listener[TimerEvent]): Unit = synchronized(listeners -= k): Unit
    override protected def addListener(k: Listener[TimerEvent]): Unit = synchronized(listeners += k): Unit
  }

  /** Ticks of the timer are delivered through this source. Note that ticks are ephemeral. */
  inline final def src: Async.Source[this.TimerEvent] = Source

  /** Starts the timer. Suspends until the timer is cancelled. */
  def run()(using Async, AsyncOperations): Unit =
    cancellationScope(this):
      loop()

  @tailrec private def loop()(using Async, AsyncOperations): Unit =
    if !isCancelled then
      try sleep(tickDuration.toMillis)
      catch case _: CancellationException => cancel()
    if !isCancelled then
      Source.tick()
      loop()

  override def cancel(): Unit = Source.cancelled()
}
