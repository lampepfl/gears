package gears.async.io
package testkit

/** Host thread helpers for demos using `Blocking` operations on multithreaded platforms. */
object HostThreads {

  /** Blocks the calling thread for `millis` milliseconds (like `Thread.sleep`), throwing `InterruptedException` if
    * interrupted. Throws `UnsupportedOperationException` on Scala.js (which is single-threaded and has no `Blocking`
    * backends).
    */
  def sleep(millis: Long): Unit = PlatformThreads.sleep(millis)

  /** Waits for ever without gears knowing: nothing that cancels a program ends this wait. A blocking sleep where there
    * are threads, which goes on if interrupted, and on Scala.js a promise that is never resolved.
    */
  def waitForever(): Nothing = PlatformThreads.waitForever()
}
