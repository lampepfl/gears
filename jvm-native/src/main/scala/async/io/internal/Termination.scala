package gears.async.io.internal

import gears.async.CompletionGroup

/** Cancels the programs that are running (`Io.run`) when the process is told to end, and keeps the process until they
  * have unwound.
  *
  * It is a shutdown hook, so it runs for `SIGINT`, `SIGTERM`, `SIGHUP` and `System.exit`, and takes no signal from the
  * program. That is the JVM's doing, and Scala Native's from 0.5.14: before it, the thread a signal interrupted was
  * stopped for good, a signal sent while the collector ran could be lost, and `SIGHUP` ran no hook (scala-native#5802,
  * #5803).
  *
  * A program that has not unwound after `Grace` is left behind, with a message.
  */
private[io] object Termination {

  /** How long programs are given to unwind, in milliseconds: 30 s, unless the environment variable
    * `GEARS_TERMINATION_GRACE_MILLIS` gives another time.
    */
  val Grace: Long =
    Option(System.getenv("GEARS_TERMINATION_GRACE_MILLIS")).flatMap(_.toLongOption).filter(_ >= 0).getOrElse(30000L)

  private val active = new java.util.HashSet[CompletionGroup]() // guarded by its own monitor
  private var terminating = false // guarded by `active`

  // Fails if the process is already ending: programs begun that late run as if there were no hook.
  try Runtime.getRuntime.addShutdownHook(new Thread(() => terminate(), "gears-termination"))
  catch case _: IllegalStateException => ()

  /** Called by `Io.run` before its program starts. Cancelling `group` cancels the program. */
  def begun(group: CompletionGroup): Unit = {
    val late = active.synchronized {
      active.add(group)
      terminating
    }
    if late then group.cancel()
  }

  /** Called by the program as its last step, and not left to the thread that called `Io.run`, which may be the one that
    * is ending the process (it called `System.exit`).
    */
  def unwound(group: CompletionGroup): Unit = active.synchronized {
    active.remove(group)
    active.notifyAll()
  }

  /** Called by `Io.run` when its backend is done. Does not return if the process is ending. */
  def ended(group: CompletionGroup): Unit = {
    unwound(group)
    if active.synchronized(terminating) then while true do Thread.sleep(Long.MaxValue)
  }

  /** The hook: cancels every program, then waits until all have unwound or `Grace` has passed. */
  private def terminate(): Unit = {
    val running = active.synchronized {
      terminating = true
      active.toArray(new Array[CompletionGroup](0))
    }
    running.foreach(_.cancel())
    val deadline = System.nanoTime() + Grace * 1000000L
    val left = active.synchronized {
      var remaining = deadline - System.nanoTime()
      while !active.isEmpty && remaining > 0 do {
        active.wait(remaining / 1000000L + 1)
        remaining = deadline - System.nanoTime()
      }
      active.size
    }
    if left > 0 then
      System.err.println(
        s"gears: the process ends with $left programs still running, $Grace ms after cancelling"
      )
  }
}
