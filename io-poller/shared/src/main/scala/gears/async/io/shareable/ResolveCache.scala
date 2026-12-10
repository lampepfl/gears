package gears.async.io
package shareable

import java.util.concurrent.ConcurrentHashMap

/** Process-wide TTL cache for host name resolutions so repeated lookups complete immediately on the caller's thread
  * without off-thread DNS calls (see `AbstractResolveOp`). Only successful lookups are cached; failures are always
  * retried. Entry expiration is measured from insertion time and is not extended on reads.
  */
object ResolveCache {

  /** Default cache TTL in seconds (30s, matching the JDK's default). */
  inline val DefaultSeconds = 30L

  /** System property (with environment variable fallback) configuring the cache TTL in seconds at startup. Values <= 0
    * disable caching.
    */
  inline val SecondsProperty = "gears.io.resolveCacheSeconds"
  inline val SecondsVariable = "GEARS_IO_RESOLVE_CACHE_SECONDS"

  /** Maximum cached host names; when exceeded, expired entries are evicted first, or the entire cache is cleared if
    * none have expired.
    */
  inline val MaxEntries = 4096

  private def configuredSeconds: Long = {
    var text = System.getProperty(SecondsProperty)
    if text == null then text = System.getenv(SecondsVariable)
    if text == null then DefaultSeconds
    else
      try text.trim.toLong
      catch
        case _: NumberFormatException =>
          System.err.println(s"[gears] warning: not a number of seconds, ignored: $text")
          DefaultSeconds
  }

  /** Configured TTL in nanoseconds, read at startup. Values <= 0 disable caching. */
  val keptNanos: Long = {
    val seconds = configuredSeconds
    if seconds > Long.MaxValue / 1_000_000_000L then Long.MaxValue else seconds * 1_000_000_000L
  }

  private final class Entry(val addresses: List[IpAddress], val lookedUp: Long)

  private val entries = new ConcurrentHashMap[String, Entry]()

  private def expired(entry: Entry, now: Long, kept: Long): Boolean = now - entry.lookedUp >= kept

  /** Returns the cached addresses for `host` if inserted less than `kept` nanoseconds before `now`, or `null`
    * otherwise.
    */
  def get(host: String, now: Long = System.nanoTime(), kept: Long = keptNanos): List[IpAddress] | Null =
    if kept <= 0 then null
    else
      val entry = entries.get(host)
      if entry == null then null
      else if expired(entry, now, kept) then
        entries.remove(host, entry): Unit
        null
      else entry.addresses

  /** Stores `addresses` for `host` stamped at `now` (no-op if `kept <= 0`). */
  def put(host: String, addresses: List[IpAddress], now: Long = System.nanoTime(), kept: Long = keptNanos): Unit =
    if kept > 0 then
      if entries.size() >= MaxEntries then
        entries.values().removeIf(entry => expired(entry, now, kept)): Unit
        if entries.size() >= MaxEntries then entries.clear()
      entries.put(host, new Entry(addresses, now)): Unit

  /** Clears all cached entries (useful in tests or when DNS records are known to have changed). */
  def clear(): Unit = entries.clear()
}
