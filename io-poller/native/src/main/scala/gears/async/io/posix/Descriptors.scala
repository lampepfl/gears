package gears.async.io.posix

import java.io.IOException
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.posix.fcntl
import scala.scalanative.posix.sys.stat
import scala.scalanative.posix.sys.statOps.*
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

import PosixErr.cError

/** Helpers for opening non-blocking POSIX file descriptors (regular files, FIFOs, and pipes). Configures write ends of
  * pipes and FIFOs so writing after the reader closes returns `EPIPE` instead of terminating the process with
  * `SIGPIPE` (using `F_SETNOSIGPIPE` on macOS, or ignoring `SIGPIPE` process-wide via `SigPipe` elsewhere).
  */
object Descriptors {

  /** `ioctl` request (`_IOW('f', 126, int)`) to toggle non-blocking mode on macOS/FreeBSD (missing from posixlib). */
  private inline val FIONBIO = 0x8004667eL

  def closeHandle(fd: Int): Unit = {
    if unistd.close(fd) != 0 then throw new IOException(s"Failed to close descriptor: ${cError()}")
  }

  /** Enables non-blocking mode on `fd` using a single `ioctl(FIONBIO)` on macOS/FreeBSD, or `fcntl` get/set flags
    * elsewhere.
    */
  def setNonBlocking(fd: Int): Unit = {
    val failed =
      if LinktimeInfo.isMac || LinktimeInfo.isFreeBSD then {
        val on = stackalloc[CInt]()
        !on = 1
        Unblocked.ioctl(fd, FIONBIO.toUSize, on) < 0
      } else {
        val flags = fcntl.fcntl(fd, fcntl.F_GETFL, 0)
        flags < 0 || fcntl.fcntl(fd, fcntl.F_SETFL, flags | fcntl.O_NONBLOCK) < 0
      }
    if failed then throw new IOException(s"Failed to set socket descriptor to non-blocking: ${cError()}")
  }

  /** Opens an existing regular file at `path` (rejecting non-regular files). */
  def openFile(path: String, write: Boolean): Int = {
    val fd = openNonBlocking(path, write)
    try if !isKind(fd, stat.S_ISREG) then throw new IOException(s"Not a regular file: $path")
    catch {
      case e: IOException =>
        unistd.close(fd)
        throw e
    }
    fd
  }

  /** Opens an existing FIFO at `path` non-blockingly (rejecting non-FIFOs; opening for writing fails if no reader is
    * attached).
    */
  def openFifo(path: String, write: Boolean): Int = {
    val fd = openNonBlocking(path, write)
    try {
      if !isKind(fd, stat.S_ISFIFO) then throw new IOException(s"Not a FIFO: $path")
      if write then noSigPipe(fd)
    } catch {
      case e: IOException =>
        unistd.close(fd)
        throw e
    }
    fd
  }

  /** Creates a non-blocking pipe and returns `(readFd, writeFd)`. */
  def pipe(): (Int, Int) = {
    val ends = stackalloc[CInt](2)
    if unistd.pipe(ends) < 0 then throw new IOException(s"Failed to create pipe: ${cError()}")
    try {
      setNonBlocking(ends(0))
      setNonBlocking(ends(1))
      noSigPipe(ends(1))
    } catch {
      case e: IOException =>
        unistd.close(ends(0))
        unistd.close(ends(1))
        throw e
    }
    (ends(0), ends(1))
  }

  private def openNonBlocking(path: String, write: Boolean): Int = {
    val fd = Zone.acquire { implicit z =>
      fcntl.open(toCString(path), (if write then fcntl.O_WRONLY else fcntl.O_RDONLY) | fcntl.O_NONBLOCK)
    }
    if fd < 0 then throw new IOException(s"Failed to open $path: ${cError()}")
    fd
  }

  private def isKind(fd: Int, kind: stat.mode_t => CInt): Boolean = {
    val info = stackalloc[stat.stat]()
    if stat.fstat(fd, info) != 0 then throw new IOException(s"Failed to inspect file: ${cError()}")
    kind(info.st_mode) != 0
  }

  /** macOS `fcntl` command suppressing `SIGPIPE` on a pipe/FIFO write fd so closed-reader writes return `EPIPE`
    * (missing from posixlib).
    */
  private inline val F_SETNOSIGPIPE = 73

  /** Prevents writes to pipe/FIFO write fd `fd` from raising `SIGPIPE` (via `F_SETNOSIGPIPE` on macOS, or by ignoring
    * `SIGPIPE` process-wide via `SigPipe` on Linux/FreeBSD).
    */
  private def noSigPipe(fd: Int): Unit =
    if LinktimeInfo.isMac then { // a link-time condition, kept apart from the runtime one
      if fcntl.fcntl(fd, F_SETNOSIGPIPE, 1) < 0 then throw new IOException(s"Failed to set F_SETNOSIGPIPE: ${cError()}")
    } else SigPipe.ignored: Unit
}
