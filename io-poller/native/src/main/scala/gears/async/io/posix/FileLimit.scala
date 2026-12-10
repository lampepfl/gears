package gears.async.io.posix

import scala.scalanative.posix.sys.resource
import scala.scalanative.posix.sys.resourceOps.*
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Raises the process soft file-descriptor limit (`RLIMIT_NOFILE`), matching the JVM's default `-XX:+MaxFDLimit`
  * behavior so servers do not hit `EMFILE` under low shell defaults (e.g., 256 on macOS). Raises the soft limit to the
  * hard limit, or—when the kernel rejects that (as on macOS above `OPEN_MAX`)—to the highest accepted power of two.
  */
private[io] object FileLimit {

  /** Resulting soft descriptor limit after attempting to raise it (evaluated once). */
  lazy val raised: Long = Zone.acquire { implicit z =>
    val limit = alloc[resource.rlimit]()
    if resource.getrlimit(resource.RLIMIT_NOFILE, limit) != 0 then -1L
    else {
      val current = limit.rlim_cur.toLong
      val hard = limit.rlim_max
      def tryRaise(to: resource.rlim_t): Boolean = {
        limit.rlim_cur = to
        resource.setrlimit(resource.RLIMIT_NOFILE, limit) == 0
      }
      if hard != resource.RLIM_INFINITY && tryRaise(hard) then hard.toLong
      else {
        // Refused, or unlimited: the highest power of two above the current limit that the kernel takes.
        var candidate = 1L << 20
        while candidate > current && !tryRaise(candidate.toUSize) do candidate >>= 1
        math.max(candidate, current)
      }
    }
  }
}
