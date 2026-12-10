package gears.io.testkit

import gears.async.io.testkit.BufferArena

/** opens an Arena that can allocate an IO backends preferred kind of ByteBuffer */
private[gears] trait Allocator {
  def open(): BufferArena
}
