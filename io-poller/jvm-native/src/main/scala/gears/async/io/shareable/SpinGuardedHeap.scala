package gears.async.io.shareable

import java.util.concurrent.atomic.AtomicBoolean

/** A timer heap guarded by a spin flag (see `BinaryTimerHeap.claimHeap`), for workers whose heap is touched almost only
  * from their own thread.
  */
private[io] trait SpinGuardedHeap extends BinaryTimerHeap {

  private val heapClaimed = new AtomicBoolean(false)

  /** Acquires `heapClaimed` with a single CAS; under rare contention, spins briefly for short critical sections before
    * yielding between retries.
    */
  protected final def claimHeap(): Unit =
    if !heapClaimed.compareAndSet(false, true) then
      var tries = 0
      while !heapClaimed.compareAndSet(false, true) do
        tries += 1
        if tries < 64 then Thread.onSpinWait() else Thread.`yield`()

  protected final def releaseHeap(): Unit = heapClaimed.set(false)
}
