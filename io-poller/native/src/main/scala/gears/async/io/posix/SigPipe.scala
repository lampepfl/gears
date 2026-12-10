package gears.async.io.posix

import scala.scalanative.libc
import scala.scalanative.posix.signal
import scala.scalanative.posix.signalOps.*
import scala.scalanative.unsafe.*

/** Process-wide `SIGPIPE` suppression for platforms lacking per-descriptor options (Linux sockets/pipes and FreeBSD
  * pipes; macOS uses `SO_NOSIGPIPE`/`F_SETNOSIGPIPE` and FreeBSD sockets use `SO_NOSIGPIPE`), so writing to a closed
  * peer returns `EPIPE` instead of terminating the process (matching JVM and Rust runtimes). Preserves any custom
  * application signal handler and only replaces `SIG_DFL`.
  */
private[io] object SigPipe {

  /** Sets `SIGPIPE` to `SIG_IGN` once if currently `SIG_DFL`; returns `true` if `SIGPIPE` is ignored. */
  lazy val ignored: Boolean = Zone.acquire { implicit z =>
    val current = alloc[signal.sigaction]()
    if signal.sigaction(signal.SIGPIPE, null, current) != 0 then false
    else if CFuncPtr.toPtr(current.sa_handler) != CFuncPtr.toPtr(libc.signal.SIG_DFL) then
      CFuncPtr.toPtr(current.sa_handler) == CFuncPtr.toPtr(libc.signal.SIG_IGN)
    else {
      val ignore = alloc[signal.sigaction]()
      ignore.sa_handler = libc.signal.SIG_IGN
      signal.sigaction(signal.SIGPIPE, ignore, null) == 0
    }
  }
}
