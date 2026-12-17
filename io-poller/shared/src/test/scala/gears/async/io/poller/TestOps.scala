package gears.async.io
package poller

import gears.async.io.shareable.TimerHeap.{TimerOp, TimerSource}
import gears.async.io.shareable.TimerHeapOp

/** Mixin for test operations allowing them to be registered on any `TimerSource` accepting `Self`. */
private[io] trait HeldOnOwnKind[Self <: TimerOp] extends TimerHeapOp { self: Self =>
  type Source = TimerSource { type Timer >: Self }
  protected final def holdTimer(source: Source): Unit = source.addTimer(this)
}
