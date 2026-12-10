package gears.async.io
package node

import gears.async.io.node.base.AbstractReadinessOp
import gears.async.io.node.base.CallOp
import gears.async.io.node.base.HandleCall
import gears.async.io.node.base.RepeatableOp
import gears.async.io.node.base.SingleUseOp
import gears.async.io.node.host.Addresses
import gears.async.io.node.host.NodeBuffer
import gears.async.io.node.host.NodeErr
import gears.async.io.node.host.NodeStream
import gears.async.io.node.host.UnixPaths
import gears.async.io.node.internal.Dgram
import gears.async.io.node.internal.Net
import gears.async.io.shareable.Moved

import java.nio.ByteBuffer
import scala.scalajs.js

/** Base single-use operation that initiates an async Node resource open and waits for completion. Cancellation or
  * timeout completes immediately and invokes `abandon` during cleanup (`finish`) so no resource leaks and `into` stays
  * empty.
  */
private[node] abstract class AbstractOpenOp[A <: AnyRef](into: Slot[A]) extends SingleUseOp with CallOp {
  private var opened = false

  override def onEntry(): Unit = Slots.requireEmpty(into)

  /** Invoked by Node's open callback: constructs and stores the handle via `make` if the operation is still pending. */
  protected final def openedAs(make: => A): Unit =
    if pending then
      try {
        into.set(make)
        opened = true
        complete(null)
      } catch case failure: Exception => complete(failure)

  /** Error callback completing the operation with an `IOException` if opening fails. */
  protected final val failed: js.Function1[js.Dynamic, Unit] = failure => complete(NodeErr.io(failure))

  /** Cleans up the partially opened Node object when opening fails, times out, or is cancelled. */
  protected def abandon(): Unit

  override protected final def finish(): Unit = if !opened then abandon()
}

/** Connects a Node IP or Unix stream socket to `address`. */
private[node] abstract class AbstractConnectOp(
    address: IpSocketAddress | UnixAddress,
    options: SocketOptions,
    into: Slot[ConnectionHandle]
) extends AbstractOpenOp[ConnectionHandle](into) {
  private var socket: js.Dynamic | Null = null

  private val connected: js.Function0[Unit] = () =>
    openedAs {
      val connecting = socket.nn
      connecting.removeListener("error", failed)
      address match {
        case unix: UnixAddress  => ConnectionHandle.unix(connecting, UnixAddress(""), unix, runOwner)
        case _: IpSocketAddress =>
          ConnectionHandle.ip(connecting, options.get(SocketOption.NoDelay) != false, runOwner)
      }
    }

  protected final def call(): Unit = {
    val to = address match {
      case IpSocketAddress(ip, port) =>
        js.Dynamic.literal(host = Addresses.host(ip), port = port, allowHalfOpen = true)
      case UnixAddress(path) => js.Dynamic.literal(path = path, allowHalfOpen = true)
    }
    val connecting = NodeErr.guard(Net.connect(to))
    socket = connecting
    connecting.once("error", failed)
    connecting.once("connect", connected)
  }

  protected final def abandon(): Unit = {
    val connecting = socket
    if connecting != null then {
      connecting.removeListener("connect", connected)
      connecting.on("error", NodeStream.ignore)
      connecting.destroy(): Unit
    }
  }
}

/** Opens a Node IP or Unix listening socket on `address`. For Unix paths, unlinks any stale socket file before binding
  * and unlinks its own socket file on close if unchanged.
  */
private[node] abstract class AbstractListenOp(
    address: IpSocketAddress | UnixAddress,
    options: SocketOptions,
    into: Slot[ListenerHandle]
) extends AbstractOpenOp[ListenerHandle](into) {
  private var server: js.Dynamic | Null = null

  private val listening: js.Function0[Unit] = () =>
    openedAs {
      val bound = server.nn
      val listener = address match {
        case unix: UnixAddress =>
          val listener = new ListenerHandle(runOwner, bound, true, unix, options)
          val own = UnixPaths.identity(unix.path)
          listener.closing = close => UnixPaths.closing(unix.path, own)(close)
          listener
        case _: IpSocketAddress =>
          val at = bound.address()
          new ListenerHandle(runOwner, bound, false, Addresses.reported(at.address, at.port), options)
      }
      bound.removeListener("error", failed)
      listener
    }

  protected final def call(): Unit = {
    val on = address match {
      case IpSocketAddress(ip, port) =>
        js.Dynamic.literal(host = Addresses.host(ip), port = port, backlog = ListenerHandle.Backlog)
      case UnixAddress(path) =>
        UnixPaths.clear(path)
        js.Dynamic.literal(path = path, backlog = ListenerHandle.Backlog)
    }
    val binding = NodeErr.guard(Net.createServer(js.Dynamic.literal(allowHalfOpen = true)))
    server = binding
    binding.once("error", failed)
    binding.once("listening", listening)
    NodeErr.guard(binding.listen(on)): Unit
  }

  protected final def abandon(): Unit = {
    val binding = server
    if binding != null then {
      binding.removeListener("listening", listening)
      binding.on("error", NodeStream.ignore)
      binding.close(): Unit
    }
  }
}

/** Accepts between 1 and `max` connections from `listener` in FIFO order with other waiting accepts. If `into` was
  * filled while waiting, leaves buffered connections on the listener for subsequent accepts.
  */
private[node] abstract class AbstractAcceptOp(
    listener: ListenerHandle,
    max: Int,
    slot: Slot[?],
    deliver: Array[ConnectionHandle] => Unit
) extends AbstractReadinessOp[ListenerHandle](listener) {
  override def onEntry(): Unit = Slots.requireEmpty(slot)

  protected final def isRead: Boolean = true

  protected final def attempt(): Moved = {
    val accepted = handle.peekArrived(max)
    if accepted == null then Moved.Blocked
    else {
      deliver(accepted)
      handle.dropArrived(accepted.length)
      Moved(accepted.length)
    }
  }
}

/** Opens a Node IP datagram socket bound to `local` (or an ephemeral address matching `remote`'s family) and optionally
  * connected to `remote`.
  */
private[node] abstract class AbstractOpenDatagramOp[H <: DatagramHandle](
    local: IpSocketAddress | Null,
    remote: IpSocketAddress | Null,
    options: SocketOptions,
    into: Slot[H]
) extends AbstractOpenOp[H](into) {
  private val v6 = (if remote != null then remote else local.nn).address.protocol == Protocol.IPv6
  private var socket: js.Dynamic | Null = null

  private val connected: js.Function0[Unit] = () =>
    openedAs {
      val opening = socket.nn
      val kind = if remote == null then SocketOption.Kind.BoundDatagram else SocketOption.Kind.ConnectedDatagram
      for (option, value) <- SocketOption.opening(options, kind) do
        option match {
          case SocketOption.ReceiveBuffer => NodeErr.guard(opening.setRecvBufferSize(value.asInstanceOf[Int])): Unit
          case SocketOption.SendBuffer    => NodeErr.guard(opening.setSendBufferSize(value.asInstanceOf[Int])): Unit
          case _                          => ()
        }
      val handle =
        if remote == null then new BoundDatagramHandle(runOwner, opening, v6)
        else new ConnectedDatagramHandle(runOwner, opening, v6, remote)
      opening.removeListener("error", failed)
      handle.asInstanceOf[H]
    }

  private val bound: js.Function0[Unit] = () =>
    if pending then
      if remote == null then connected()
      else
        try socket.nn.connect(remote.port, Addresses.host(remote.address), connected): Unit
        catch case js.JavaScriptException(failure) => complete(NodeErr.io(failure))

  protected final def call(): Unit = {
    val opening = NodeErr.guard(Dgram.createSocket(js.Dynamic.literal(`type` = if v6 then "udp6" else "udp4")))
    socket = opening
    opening.on("error", failed)
    val to = js.Dynamic.literal(
      address = if local != null then Addresses.host(local.address) else if v6 then "::" else "0.0.0.0",
      port = if local != null then local.port else 0,
      exclusive = true
    )
    NodeErr.guard(opening.bind(to, bound)): Unit
  }

  protected final def abandon(): Unit = {
    val opening = socket
    if opening != null then {
      opening.on("error", NodeStream.ignore)
      try opening.close(): Unit
      catch case _: js.JavaScriptException => () // not bound yet, or closed by its failure
    }
  }
}

/** Receives one datagram into `buf` (cleared first, flipped afterward) and writes the sender into `from` if non-null,
  * queued in FIFO order with other waiting receives. If `from` was filled while waiting, leaves the packet buffered.
  */
private[node] abstract class AbstractReceiveOp(
    socket: DatagramHandle,
    buf: ByteBuffer,
    from: Slot[IpSocketAddress] | Null
) extends AbstractReadinessOp[DatagramHandle](socket) {
  override def onEntry(): Unit = {
    if from != null then Slots.requireEmpty(from)
    if buf.capacity() == 0 then
      throw new IllegalArgumentException("A receive into a buffer of no capacity would drop a whole packet")
  }

  protected final def isRead: Boolean = true

  protected final def attempt(): Moved = {
    val packet = handle.peekPacket()
    if packet == null then Moved.Blocked
    else {
      if from != null then {
        if !from.isEmpty then throw new IllegalArgumentException("The receive's slot was filled while it waited")
        from.set(handle.senderOf(packet))
      }
      val bytes = packet.bytes
      buf.clear()
      NodeBuffer.fillFrom(buf, bytes, math.min(bytes.length, buf.capacity())) // the rest dropped
      buf.flip()
      handle.dropPacket()
      Moved(buf.remaining())
    }
  }
}

/** Sends the remaining bytes of `bufs` in order as one datagram to `to` (or to the connected peer if `null`). Once
  * handed to Node, the send cannot be cancelled: cancellation or timeout waits for Node's callback, and closing the
  * socket waits for in-flight sends.
  */
private[node] abstract class AbstractSendOp(
    protected val handle: DatagramHandle,
    bufs: Array[ByteBuffer],
    to: IpSocketAddress | Null
) extends RepeatableOp
    with HandleCall[DatagramHandle] {
  override def onEntry(): Unit =
    if to == null && NodeBuffer.remaining(bufs) == 0 then
      throw new IllegalArgumentException("A connected datagram socket sends no empty packet")

  /** Node send callback: because the packet was already submitted, completes normally unless Node itself reports an
    * error.
    */
  private val sent: js.Function1[js.Dynamic, Unit] = failure => {
    returned(): Unit
    if NodeErr.failed(failure) then complete(NodeErr.io(failure))
    else {
      bufs.foreach(buf => buf.position(buf.limit()))
      complete(null)
    }
  }

  protected final def call(): Unit = calling {
    handle.takeFailure()
    // Copied without consuming: the buffers are consumed once the packet has been sent, not if the send fails.
    handle.sendFrom(bufs, to, sent)
  }
}
