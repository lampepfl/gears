package gears.async.io.internal

import scala.scalanative.posix.signal.{SIGHUP, SIGINT, SIGTERM}
import scala.scalanative.unsafe.*

/** Hears the signals that tell the process to end, `SIGINT`, `SIGTERM` and `SIGHUP`, and ends it as `System.exit` does,
  * with 128 + the signal's number, which runs the shutdown hooks (`Termination` is one).
  *
  * It takes the place of Scala Native's own handling of them (0.5.13), which leaves the thread that a signal interrupts
  * stopped for good, so a program on that thread cannot unwind (scala-native#5802), and which does not cover `SIGHUP`
  * (scala-native#5803). Here a thread of its own waits for the signals, and the handler leaves the interrupted thread
  * to go on (`gears_termination.c`).
  *
  * A signal that the process ignores stays ignored. A handler that the application installed before is replaced, and
  * one it installs later replaces this: set the environment variable `GEARS_TERMINATION_SIGNALS` to `off` to leave
  * signals to the application, or to Scala Native.
  */
private[internal] object TerminationSignals {

  /** Starts listening, once. Does nothing where there are no such signals, or if it is turned off. */
  def listen(): Unit = listening

  private lazy val listening: Unit =
    if !Option(System.getenv("GEARS_TERMINATION_SIGNALS")).contains("off") then {
      val signals = stackalloc[CInt](3)
      signals(0) = SIGINT
      signals(1) = SIGTERM
      signals(2) = SIGHUP
      if glue.gears_termination_listen(signals, 3) == 0 then {
        val listener = new Thread(() => exitOnSignal(), "gears-termination-signals")
        listener.setDaemon(true)
        listener.start()
      }
    }

  private def exitOnSignal(): Unit = {
    val signal = glue.gears_termination_wait()
    if signal > 0 then System.exit(128 + signal)
  }

  @extern
  private object glue {
    def gears_termination_listen(signals: Ptr[CInt], count: CInt): CInt = extern

    @blocking
    def gears_termination_wait(): CInt = extern
  }
}
