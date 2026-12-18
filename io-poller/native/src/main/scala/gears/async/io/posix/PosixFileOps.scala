package gears.async.io
package posix

import java.io.IOException
import scala.scalanative.posix.errno
import scala.scalanative.posix.sys.stat
import scala.scalanative.posix.sys.statOps.*
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*

import PosixErr.cError

object PosixFileOps {

  /** Identity of a filesystem entry (device, inode, and whether it is a socket), used to verify a path still refers to
    * the same bound socket file.
    */
  final case class FileId(device: Long, inode: Long, socket: Boolean)

  def fileId(path: CString): FileId | Null = {
    val info = stackalloc[stat.stat]()
    if stat.lstat(path, info) != 0 then { // posixlib's wrapper returns 1 on failure, not -1
      if errno.errno == errno.ENOENT then null
      else throw new IOException(s"Failed to inspect ${fromCString(path)}: ${cError()}")
    } else FileId(info.st_dev.toLong, info.st_ino.toLong, stat.S_ISSOCK(info.st_mode) != 0)
  }

  /** Unlinks `path` only if it still matches `id` (leaving intact any socket file created later by another listener).
    */
  def unlinkIfStill(path: CString, id: FileId): Unit = {
    val now = fileId(path)
    if now != null && now.nn.device == id.device && now.nn.inode == id.inode then safeUnlink(path)
  }

  /** Unlinks `path`, ignoring `ENOENT` if it has already been removed.
    *
    * @throws java.io.IOException
    *   if `unlink` fails with any error other than `ENOENT`
    */
  def safeUnlink(path: CString): Unit = {
    val rmErr = unistd.unlink(path) // remove the socket file if it already exists
    if (rmErr < 0 && errno.errno != errno.ENOENT) {
      throw new IOException(
        s"Failed to unlink existing socket at ${fromCString(path)}: ${cError()}"
      )
    }
  }
}
