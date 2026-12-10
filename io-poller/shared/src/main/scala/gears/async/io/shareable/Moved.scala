package gears.async.io.shareable

/** Result of a single non-blocking I/O attempt: either a non-negative count of bytes/items transferred, `EndOfStream`
  * (`0`), or `Blocked` (`-1`, handle not ready). Provides a uniform convention across all backends and operations
  * instead of platform-specific sentinels.
  *
  * Keeping the exact count (rather than just a boolean) lets a handle compare what was transferred against what the
  * event source reported as available, detecting when it is drained so the next operation can skip a redundant attempt
  * (see `HandleReadiness.report`).
  */
opaque type Moved = Int

object Moved:

  /** Sentinel indicating the handle was not ready (no work done; the operation must wait). */
  inline def Blocked: Moved = -1

  /** Sentinel indicating end-of-stream (attempt completed with zero bytes moved). */
  inline def EndOfStream: Moved = 0

  /** Constructs a `Moved` for a non-negative `count` of bytes or items transferred (for reads, `0` denotes EOF). */
  inline def apply(count: Int): Moved = count

  /** Like `apply`, for a `Long` count (e.g., from a vectored I/O call). Clamped to `Int.MaxValue` so overflow cannot
    * wrap to `0` (`EndOfStream`) or a negative value (`Blocked`); the actual transfer is unaffected.
    */
  def of(count: Long): Moved = if count > Int.MaxValue then Int.MaxValue else count.toInt

  extension (moved: Moved)

    /** Returns `true` if the handle was not ready. */
    inline def isBlocked: Boolean = moved < 0

    /** Number of bytes or items transferred by a non-blocked attempt. */
    inline def count: Int = moved

/** Result of `ReadinessOp.readyWakeup` when an operation is woken by a readiness report: a non-negative transfer count
  * if work succeeded, `Blocked` if the handle was not actually ready (operation stays claimed and waiting), or
  * `SettledOtherwise` if the operation was already settled (e.g., cancelled or failed) without performing work.
  */
opaque type Readiness = Int

object Readiness:

  /** The handle was not actually ready; the operation remains claimed and registered as a waiter. */
  inline def Blocked: Readiness = -1

  /** The operation was settled (e.g., cancelled or failed) without performing its work. */
  inline def SettledOtherwise: Readiness = -2

  /** Converts a `Moved` attempt result into a `Readiness` result (`Blocked` or completed count). */
  inline def of(moved: Moved): Readiness = moved

  extension (readiness: Readiness)

    /** Returns `true` if the handle was not actually ready. */
    inline def isBlocked: Boolean = readiness == -1

    /** Returns `true` if work transferred at least `available` bytes, meaning the handle is drained until the next
      * readiness report. Returns `false` at EOF (zero bytes moved, since no further report will follow) and when
      * `available` exceeds `Int.MaxValue` (conservatively preferring another attempt).
      */
    inline def took(available: Long): Boolean = readiness > 0 && readiness >= available
