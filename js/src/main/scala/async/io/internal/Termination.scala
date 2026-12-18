package gears.async.io.internal

import gears.async.CompletionGroup

import scala.collection.mutable
import scala.scalajs.js
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

/** Cancels the programs that are running (`Io.run`) when the process is told to end, and ends the process once they
  * have unwound.
  *
  * Scala.js has no shutdown hooks. So while a program runs, `SIGINT`, `SIGTERM` and `SIGHUP` are listened for, and
  * `process.exit` is replaced by one that cancels the programs first. The process ends with 128 plus the signal's
  * number, or with the status `process.exit` was given. A caller of `process.exit` is returned to, unlike Node's own.
  *
  * A program that has not unwound after `Grace` is left behind, with a message. Outside Node, as in a browser, this
  * does nothing.
  */
private[io] object Termination {

  private val process = js.Dynamic.global.process
  private val onNode = js.typeOf(process) != "undefined" && js.typeOf(process.on) == "function"

  /** How long programs are given to unwind, in milliseconds: 30 s, unless the environment variable
    * `GEARS_TERMINATION_GRACE_MILLIS` gives another time.
    */
  val Grace: Int = {
    val set = if onNode then process.env.GEARS_TERMINATION_GRACE_MILLIS else js.undefined
    (if js.typeOf(set) == "string" then set.asInstanceOf[String].toIntOption else None).filter(_ >= 0).getOrElse(30000)
  }

  private val active = mutable.LinkedHashSet[CompletionGroup]()
  private var status = -1 // the exit status, once the process is ending
  private var exit: js.Dynamic = null // Node's own `process.exit`, while it is replaced

  private val interrupted: js.Function0[Unit] = () => terminate(128 + 2)
  private val terminated: js.Function0[Unit] = () => terminate(128 + 15)
  private val hungUp: js.Function0[Unit] = () => terminate(128 + 1)

  // Replaces `process.exit`. Given no status, it uses `process.exitCode`, as Node does.
  private val exiting: js.Function1[js.UndefOr[Int], Unit] = asked =>
    terminate(asked.getOrElse {
      val set = process.exitCode
      if js.typeOf(set) == "number" then set.asInstanceOf[Int] else 0
    })

  private def exitWith(code: Int): Unit = exit.call(process, code): Unit

  /** Called by `Io.run` before its program starts. Cancelling `group` cancels the program. */
  def begun(group: CompletionGroup): Unit = if onNode then {
    if active.isEmpty && status < 0 then {
      process.on("SIGINT", interrupted)
      process.on("SIGTERM", terminated)
      process.on("SIGHUP", hungUp)
      exit = process.exit
      process.exit = exiting
    }
    active += group
    if status >= 0 then group.cancel()
  }

  /** Called by the program as its last step. Nothing to do with one thread: `ended` follows at once. */
  def unwound(group: CompletionGroup): Unit = ()

  /** Called by `Io.run` when its backend is done. Does not return if the process is ending. */
  def ended(group: CompletionGroup): Unit = if onNode then {
    active -= group
    if status >= 0 then {
      if active.isEmpty then exitWith(status)
      js.await(new js.Promise[Unit]((_, _) => ())): Unit // never resolved: the last program to end exits the process
    } else if active.isEmpty then {
      process.off("SIGINT", interrupted)
      process.off("SIGTERM", terminated)
      process.off("SIGHUP", hungUp)
      process.exit = exit
      exit = null
    }
  }

  /** Cancels every program, and exits after `Grace` if they have not all unwound. */
  private def terminate(code: Int): Unit =
    if status < 0 then {
      status = code
      val late: js.Function0[Unit] = () => {
        js.Dynamic.global.console.error(
          s"gears: the process ends with ${active.size} programs still running, $Grace ms after cancelling"
        )
        exitWith(code)
      }
      js.Dynamic.global.setTimeout(late, Grace).unref()
      active.toList.foreach(_.cancel())
    }
}
