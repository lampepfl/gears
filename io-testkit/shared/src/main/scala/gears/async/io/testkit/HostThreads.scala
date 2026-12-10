package gears.async.io
package testkit

/** Host thread helpers for demos using `Blocking` operations on multithreaded platforms. */
object HostThreads {

  /** Blocks the calling thread for `millis` milliseconds (like `Thread.sleep`), throwing `InterruptedException` if
    * interrupted. Throws `UnsupportedOperationException` on Scala.js (which is single-threaded and has no `Blocking`
    * backends).
    */
  def sleep(millis: Long): Unit = PlatformThreads.sleep(millis)
}
