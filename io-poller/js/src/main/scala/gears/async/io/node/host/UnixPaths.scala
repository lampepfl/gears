package gears.async.io.node.host

import gears.async.io.node.internal.Fs

import java.io.IOException
import scala.scalajs.js

/** Filesystem helpers for managing Unix domain listener socket files. */
private[node] object UnixPaths {
  private val asBigInts = js.Dynamic.literal(throwIfNoEntry = false, bigint = true)
  private var renames = 0L

  /** Returns a `"dev:ino"` identity string for `path` (not following symlinks), or `null` if absent. */
  def identity(path: String): String | Null =
    try
      Fs.lstatSync(path, asBigInts).toOption match {
        case Some(stat) => s"${stat.dev}:${stat.ino}"
        case None       => null
      }
    catch case _: js.JavaScriptException => null

  /** Unlinks an existing Unix socket file at `path` before binding; throws `IOException` without deleting if `path` is
    * any other file type.
    */
  def clear(path: String): Unit = NodeErr.guard {
    Fs.lstatSync(path, asBigInts).toOption match {
      case Some(stat) =>
        if !stat.isSocket().asInstanceOf[Boolean] then throw new IOException(s"$path exists and is not a socket")
        Fs.unlinkSync(path)
      case None => ()
    }
  }

  /** Runs `close` for a Unix listener that originally bound `path` with identity `own`. Because Node unconditionally
    * unlinks `path` synchronously during `server.close()`, if a newer listener has replaced `path`, temporarily renames
    * it aside and restores it within the same event-loop turn.
    */
  def closing(path: String, own: String | Null)(close: () => Unit): Unit = {
    val there = identity(path)
    if there == null || there == own then close()
    else {
      renames += 1
      val aside = s"$path.$renames.kept"
      val moved =
        try {
          Fs.renameSync(path, aside)
          true
        } catch case _: js.JavaScriptException => false
      try close()
      finally
        if moved then
          try Fs.renameSync(aside, path)
          catch case _: js.JavaScriptException => ()
    }
  }
}
