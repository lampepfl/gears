package gears.async.io
package uring

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import scala.scalanative.libc.stdlib
import scala.scalanative.libc.string
import scala.scalanative.memory.PointerBuffer
import scala.scalanative.posix.errno
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.util.control.NonFatal

import uring.*

private[uring] object Receive {

  // - `false` in the property, or in the variable when the property is not set, turns multishot receives off
  inline val EnabledProperty = "gears.io.uring.multishot"
  inline val EnabledVariable = "GEARS_IO_URING_MULTISHOT"

  val enabled: Boolean = {
    var text = System.getProperty(EnabledProperty)
    if text == null then text = System.getenv(EnabledVariable)
    text == null || !text.trim.equalsIgnoreCase("false")
  }

  inline val Group = 0
  inline val Entries = 512
  inline val Size = 4096

  // - a read of more goes to the kernel itself: copying it through the provided buffers costs more than it saves
  inline val LargestRead = 16 * 1024

  // - a connection that holds this many with no read waiting stops receiving, and the kernel's flow control holds the
  //   sender back; the stop lands after the burst the kernel is receiving, which may take every free buffer, and the
  //   worker's other reads then go to the kernel themselves until those are read
  inline val MostQueued = 16
}

// - its worker's alone
private[uring] final class BufferRing(ring: Ring, entries: Int) {
  import Receive.Size

  private val base: Ptr[Byte] = {
    val memory = stdlib.malloc((entries.toLong * Size).toCSize)
    if memory == null then throw new OutOfMemoryError("io_uring's provided buffers")
    memory
  }
  private var ringOfBuffers: Ptr[Byte] =
    try ring.setupBufRing(entries, Receive.Group, base, Size)
    catch {
      case failure: Throwable =>
        stdlib.free(base)
        throw failure
    }
  private var lent = 0

  def free: Int = entries - lent

  def address(bid: Int): Ptr[Byte] = base + bid.toLong * Size

  def taken(): Unit = lent += 1

  def recycle(bid: Int): Unit = {
    uring.buf_ring_recycle(ringOfBuffers, entries.toUInt, base, Size.toUInt, bid)
    lent -= 1
  }

  // - once nothing is armed on the ring: the kernel writes into these until its receives end
  def close(): Unit =
    if ringOfBuffers != null then {
      ring.freeBufRing(ringOfBuffers, entries, Receive.Group)
      ringOfBuffers = null
      stdlib.free(base)
    }
}

// - its worker's alone, on which every read of the connection is performed
private[uring] final class Receiver(val worker: UringWorker, val handle: UringHandle, buffers: BufferRing) {
  private var bids = new Array[Int](8)
  private var lengths = new Array[Int](8)
  private var head = 0
  private var count = 0
  private var taken = 0

  private var isArmed = false
  private var isStopping = false
  private var entryId = 0L
  private var entry: Ptr[uring.io_uring_sqe] | Null = null
  private var hasEnded = false
  private var failure = 0
  private var lost: IOException | Null = null
  @volatile private var shown = Receiver.Idle

  def armed: Boolean = isArmed
  def stopping: Boolean = isStopping
  def id: Long = entryId
  def sqe: Ptr[uring.io_uring_sqe] = entry.nn
  def ended: Boolean = hasEnded

  def queued: Int = count
  def hasQueued: Boolean = count > 0

  // - a read may go to the kernel itself only while it is idle: nothing received waits, and nothing more can come
  def idle: Boolean = count == 0 && !isArmed && !hasEnded && failure == 0 && lost == null

  // - read on any worker: an idle receiver changes only by a read, which holds its handle's reading direction, so a
  //   read on another worker may take its place
  def movable: Boolean = shown == Receiver.Idle

  def waitsForBytes: Boolean = shown == Receiver.Waiting

  private def settle(): Unit = {
    val now =
      if idle then Receiver.Idle
      else if isArmed && count == 0 && !hasEnded && failure == 0 && lost == null then Receiver.Waiting
      else Receiver.Holding
    if now != shown then shown = now
  }

  def armedAs(id: Long, sqe: Ptr[uring.io_uring_sqe]): Unit = {
    isArmed = true
    entryId = id
    entry = sqe
    settle()
  }

  def disarmed(): Unit = {
    isArmed = false
    isStopping = false
    settle()
  }

  def stopAsked(): Unit = isStopping = true

  def completed(res: Int): Unit = {
    if res == 0 then hasEnded = true
    else if res < 0 && res != -errno.ENOBUFS && res != -errno.ECANCELED then failure = res
    settle()
  }

  def lose(cause: IOException): Unit = {
    lost = cause
    drop()
  }

  def add(bid: Int, length: Int): Unit = {
    if count == bids.length then grow()
    val at = (head + count) % bids.length
    bids(at) = bid
    lengths(at) = length
    count += 1
    settle()
  }

  private def grow(): Unit = {
    val n = bids.length * 2
    val b = new Array[Int](n)
    val l = new Array[Int](n)
    var i = 0
    while i < count do {
      b(i) = bids((head + i) % bids.length)
      l(i) = lengths((head + i) % bids.length)
      i += 1
    }
    bids = b
    lengths = l
    head = 0
  }

  def take(into: ByteBuffer): Unit = {
    while into.hasRemaining && count > 0 do {
      val bid = bids(head)
      val left = lengths(head) - taken
      val n = math.min(into.remaining(), left)
      if Memory.addressable(into) then {
        string.memcpy(Memory.at(into), buffers.address(bid) + taken, n.toCSize): Unit
        into.position(into.position() + n)
      } else into.put(PointerBuffer.wrap(buffers.address(bid) + taken, n))
      if n == left then {
        head = (head + 1) % bids.length
        count -= 1
        taken = 0
        buffers.recycle(bid)
      } else taken += n
    }
    settle()
  }

  def drop(): Unit = {
    while count > 0 do {
      if lost == null then buffers.recycle(bids(head))
      head = (head + 1) % bids.length
      count -= 1
      taken = 0
    }
    settle()
  }

  def outcome(what: => String): Boolean =
    if lost != null then throw lost.nn
    else if failure != 0 then throw Results.failure(s"Failed to $what", failure)
    else ended
}

private[uring] object Receiver {
  inline val Idle = 0
  inline val Waiting = 1
  inline val Holding = 2
}

// - its worker's alone, but `readsOnReceives`, which a read leaving its parking counts down from any thread, and
//   `release` and `endReceive`, which go to the worker as ring tasks
private[uring] final class Receives(worker: UringWorker, ring: Ring) {
  private var buffers: BufferRing | Null = null
  private var receivesOff = !Receive.enabled
  private var nextReceive = Ring.ReceiveBase
  private val armed = scala.collection.mutable.LongMap.empty[Receiver]
  private val receivers = scala.collection.mutable.HashSet.empty[Receiver]
  private[uring] val readsOnReceives = new AtomicInteger()

  private[uring] def receiverCount: Int = receivers.size

  // - set by tests, for refusals the kernel cannot be made to give at will
  private[uring] var faults: Receives.Faults | Null = null

  @volatile private[uring] var keptBuffers = false

  private[uring] def freeBuffers: Int = {
    val b = buffers
    if b == null then Receive.Entries else b.free
  }

  private[uring] def takesReceives: Boolean = !(receivesOff || worker.givenUp || ring.isClosed)

  private[uring] def receiverFor(h: UringHandle, from: Receiver | Null): Receiver | Null =
    if !takesReceives then null
    else {
      if buffers == null then
        try buffers = new BufferRing(ring, Receive.Entries)
        catch case _: (IOException | OutOfMemoryError) => receivesOff = true
      if buffers == null then null
      else {
        val r = new Receiver(worker, h, buffers.nn)
        if !h.takeReceiver(from, r) then null
        else {
          receivers += r
          if from != null then from.worker.receives.forget(from)
          r
        }
      }
    }

  private def forget(r: Receiver): Unit = worker.runOnRing(() => receivers -= r)

  // - an armed receive is work claimed on its handle, as a command in the kernel is: the descriptor closes once it ends
  private[uring] def arm(r: Receiver): Boolean =
    r.armed || r.idle && !r.handle.isClosing && !ring.isClosed && buffers.nn.free > 0 && claimed(r.handle) && {
      val id = nextReceive
      val sqe =
        try ring.armReceive(r.handle.fd, Receive.Group, id)
        catch {
          case failure: Throwable =>
            r.handle.releaseWork()
            throw failure
        }
      if sqe == null then {
        r.handle.releaseWork()
        false
      } else {
        nextReceive += 1
        r.armedAs(id, sqe.nn)
        armed(id) = r
        true
      }
    }

  private def claimed(h: UringHandle): Boolean =
    try {
      h.claimWork()
      true
    } catch case _: IOException => false

  private def disarmed(r: Receiver): Unit = {
    armed -= r.id
    r.disarmed()
    r.handle.releaseWork()
  }

  // - one the ring has not submitted yet becomes a no-op: a cancel would not find it, and it would stay armed
  // - a cancel that finds the receive running is refused: it is asked again at the next of its completions
  private[uring] def stopReceive(r: Receiver): Unit =
    if r.armed && !r.stopping && !ring.isClosed then
      if ring.pending(r.sqe, r.id) then {
        ring.nop(r.sqe)
        disarmed(r)
      } else if faults != null && faults.nn.refuseStop() then ()
      else {
        val res = ring.cancelNow(r.id, wait = false)
        if res == 0 || res == -errno.ENOENT then r.stopAsked()
      }

  /** Stops `r` for a read on another worker that waits to take it over, and wakes that read once it may. */
  private[uring] def release(r: Receiver): Unit =
    worker.runOnRing { () =>
      stopReceive(r)
      wakeParked(r)
    }

  private def wakeParked(r: Receiver): Unit = {
    val h = r.handle
    val waiting = h.parked
    if waiting != null && (r.hasQueued || !r.armed || h.isClosing) && waiting.leaveParking() then
      waiting.owner.nn.startTurn(waiting)
  }

  private[uring] def endReceive(r: Receiver): Unit =
    worker.runOnRing { () =>
      stopReceive(r)
      r.drop()
      if !r.armed then receivers -= r
    }

  private[uring] def received(id: Long, res: Int, flags: Int): Unit = {
    val r = armed.getOrNull(id)
    if r != null then {
      val h = r.handle
      if (flags & IORING_CQE_F_BUFFER) != 0 then {
        val b = buffers.nn
        b.taken()
        val bid = flags >>> IORING_CQE_BUFFER_SHIFT
        if h.isClosing || res <= 0 then b.recycle(bid) else r.add(bid, res)
      }
      if (flags & IORING_CQE_F_MORE) == 0 then disarmed(r)
      r.completed(res)
      if h.isClosing then {
        stopReceive(r)
        r.drop()
        if !r.armed then receivers -= r
      } else {
        // - a read waiting on it waits for its stop if it does not arm receives, or waits to take it over
        val stops = h.parked match {
          case read: Receiving if read.waitsOnReceiver => read.wantsStop
          case _                                       => r.queued >= Receive.MostQueued
        }
        if stops then stopReceive(r)
      }
      wakeParked(r)
    }
  }

  /** The ring failed: every receive is cancelled, waiting, and lost; the reads waiting on them on other workers start
    * again there, and those on this one are returned, for the worker to settle.
    */
  private[uring] def lose(): Array[Command] = {
    val lost = new IOException("The io_uring worker's ring is gone")
    var letGo = true
    // - a snapshot: a disarm may close its handle, whose last act ends its receive here
    val all = receivers.toArray
    for r <- all do {
      if r.armed then {
        val res =
          if faults != null && faults.nn.failCancel() then -errno.EALREADY else ring.cancelNow(r.id, wait = true)
        if res != 0 && res != -errno.ENOENT then letGo = false
        try disarmed(r)
        catch case NonFatal(e) => e.printStackTrace()
      }
      r.lose(lost)
    }
    receivers.clear()
    armed.clear()
    val b = buffers
    buffers = null
    receivesOff = true
    // - a receive the kernel has not let go of may still write into them: they are kept, as `UringScheduler.kept` keeps
    //   the commands' memory
    if b != null then if letGo then b.close() else keptBuffers = true
    val here = scala.collection.mutable.ArrayBuffer.empty[Command]
    for r <- all do {
      val waiting = r.handle.parked
      if waiting != null && waiting.leaveParking() then
        if waiting.owner eq worker then here += waiting else waiting.owner.nn.startTurn(waiting)
    }
    here.toArray
  }
}

private[uring] object Receives {
  final class Faults(var stopsToRefuse: Int = 0, var cancelsToFail: Int = 0) {
    def refuseStop(): Boolean = stopsToRefuse > 0 && { stopsToRefuse -= 1; true }
    def failCancel(): Boolean = cancelsToFail > 0 && { cancelsToFail -= 1; true }
  }
}
