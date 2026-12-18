package gears.async.io
package shareable

import java.nio.ByteBuffer

/** Receives one packet on a datagram socket, waiting if none is available. Concurrent receives on the same socket take
  * turns, each receiving a complete packet (see `WaiterQueue`). If `from` is non-null, it receives the packet's sender
  * address.
  */
abstract class AbstractReceiveOp[H <: ReadinessHandle, A <: AnyRef](
    socket: H,
    buf: ByteBuffer,
    from: Slot[A] | Null
) extends AbstractReadinessOp[H](socket) {
  Checks.checkFillable(buf)

  /** Attempts to receive one packet into `buf` (clearing it first, flipping it afterward, and discarding excess bytes)
    * and writes its sender address into `from` if non-null. Returns `true` if a packet was received, or `false` if none
    * was ready. Must not block.
    */
  protected def receive(socket: H, buf: ByteBuffer, from: Slot[A] | Null): Boolean

  protected final def isRead: Boolean = true

  override def onEntry(): Unit =
    super.onEntry()
    if buf.capacity() == 0 then throw Checks.noCapacity(buf)
    if from != null then Checks.checkEmpty(from)

  protected final def attempt(): Moved = if receive(socket, buf, from) then Moved(1) else Moved.Blocked
}

/** Sends the remaining bytes of `bufs` in order as a single datagram packet, waiting if the socket has no buffer space.
  * Concurrent sends on the same socket take turns. On a `connected` socket, empty packets are rejected (see
  * `IpDatagrams.send`).
  */
abstract class AbstractSendOp[H <: ReadinessHandle](
    socket: H,
    bufs: Array[ByteBuffer],
    connected: Boolean
) extends AbstractReadinessOp[H](socket) {
  Checks.checkBuffers(bufs)

  /** Attempts to send the remaining bytes of `bufs` as one packet, consuming them. Returns `true` if sent, or `false`
    * if the socket had no buffer space. Must not block.
    */
  protected def send(socket: H, bufs: Array[ByteBuffer]): Boolean

  protected final def isRead: Boolean = false

  override def onEntry(): Unit =
    super.onEntry()
    if connected && !Checks.anyRemaining(bufs) then throw Checks.emptyPacket(bufs(0))

  protected final def attempt(): Moved = if send(socket, bufs) then Moved(1) else Moved.Blocked
}
