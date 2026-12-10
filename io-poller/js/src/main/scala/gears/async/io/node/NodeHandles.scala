package gears.async.io
package node

import gears.async.io.node.base.BaseHandle
import gears.async.io.node.base.WaitableHandle
import gears.async.io.node.host.Addresses
import gears.async.io.node.host.ByteSink
import gears.async.io.node.host.ByteSource
import gears.async.io.node.host.NodeBuffer
import gears.async.io.node.host.NodeErr
import gears.async.io.node.host.NodeGlue
import gears.async.io.node.host.NodeStream
import gears.async.io.node.internal.Fs
import gears.async.io.shareable.HandleOwner

import java.io.IOException
import java.nio.ByteBuffer
import scala.scalajs.js
import scala.scalajs.js.typedarray.TypedArrayBufferOps.*
import scala.scalajs.js.typedarray.Uint8Array

/** Base handle for the Node.js backend wrapping a Node I/O object (see `BaseHandle` for close semantics). */
sealed abstract class NodeHandle(kind: String, owner: HandleOwner) extends BaseHandle(owner) {
  private val id = NodeHandle.next()

  override def toString: String = s"$kind #$id"
}

private[node] object NodeHandle {
  private var ids = 0L

  private def next(): Long = {
    ids += 1
    ids
  }
}

/** A handle that can be read as a stream. */
sealed trait NodeReadable extends NodeHandle

/** A handle that can be written as a stream. */
sealed trait NodeWritable extends NodeHandle

/** Stream-readable handle backed by a Node `ByteSource` whose operations wait for read readiness. */
sealed trait StreamReadable extends NodeReadable, WaitableHandle {
  private[node] def source: ByteSource
}

/** Stream-writable handle backed by a Node `ByteSink` whose operations wait for write readiness. */
sealed trait StreamWritable extends NodeWritable, WaitableHandle {
  private[node] def sink: ByteSink
}

/** Base handle for a stream supporting one waiting operation per direction. Installs a single readiness callback on the
  * underlying `ByteSource`/`ByteSink` at construction time so registering a waiting operation requires no Node listener
  * allocations.
  */
sealed abstract class StreamHandle(kind: String, owner: HandleOwner, reads: ByteSource | Null, writes: ByteSink | Null)
    extends NodeHandle(kind, owner)
    with WaitableHandle {
  if reads != null then reads.onReadable = () => ready(read = true)
  if writes != null then writes.onWritable = () => ready(read = false)

  override protected def listen(read: Boolean, on: Boolean): Unit =
    if read && reads != null then reads.listening(on)

  /** Closes the read side and (if distinct) the write side, completing once both finish closing. */
  protected def closeObject(): Boolean = {
    val done = () => completeClose()
    if reads != null then reads.close(done)
    else writes.nn.close(done)
  }
}

/** Read-only stream handle (such as a FIFO's read end). */
final class ReadEnd private[node] (kind: String, owner: HandleOwner, private[node] val source: ByteSource)
    extends StreamHandle(kind, owner, source, null)
    with StreamReadable

/** Write-only stream handle (such as a FIFO's write end). */
final class WriteEnd private[node] (kind: String, owner: HandleOwner, private[node] val sink: ByteSink)
    extends StreamHandle(kind, owner, null, sink)
    with StreamWritable

/** Connected IP or Unix stream socket handle. Snapshots local and remote addresses on creation because Node clears them
  * once the socket ends.
  */
final class ConnectionHandle private (
    owner: HandleOwner,
    socket: js.Dynamic,
    stream: NodeStream,
    private[node] val unix: Boolean,
    private var knownLocal: IpSocketAddress | UnixAddress | Null,
    private var knownPeer: IpSocketAddress | UnixAddress | Null,
    private var noDelay: Boolean
) extends StreamHandle(if unix then "Unix connection" else "connection", owner, stream, stream)
    with StreamReadable
    with StreamWritable {
  if !unix then socket.setNoDelay(noDelay)

  // An IP connection's addresses are asked of Node when they are first asked for here, as the system is asked on the
  // other platforms: each is two calls to the system that most connections never need. Asked once the socket has
  // gone, Node has none to give, and the asking fails.

  private[node] def local: IpSocketAddress | UnixAddress = {
    if knownLocal == null then knownLocal = Addresses.reported(socket.localAddress, socket.localPort)
    knownLocal.nn
  }

  private[node] def peer: IpSocketAddress | UnixAddress = {
    if knownPeer == null then knownPeer = Addresses.reported(socket.remoteAddress, socket.remotePort)
    knownPeer.nn
  }

  private[node] def source: ByteSource = stream
  private[node] def sink: ByteSink = stream

  private[node] def shutdownOutput(): Unit = stream.shutdown()

  private[node] def kind: SocketOption.Kind =
    if unix then SocketOption.Kind.UnixConnection else SocketOption.Kind.Connection

  private[node] def option(option: SocketOption[?]): Any = option match {
    case SocketOption.NoDelay => noDelay
    case other                => throw new IllegalArgumentException(s"This backend has no socket option $other")
  }

  private[node] def setOption(option: SocketOption[?], value: Any): Unit = option match {
    case SocketOption.NoDelay =>
      NodeErr.guard(socket.setNoDelay(value.asInstanceOf[Boolean]))
      noDelay = value.asInstanceOf[Boolean]
    case other => throw new IllegalArgumentException(s"This backend has no socket option $other")
  }
}

private[node] object ConnectionHandle {

  /** Wraps a connected Node IP `net.Socket` in a `ConnectionHandle`. */
  def ip(socket: js.Dynamic, noDelay: Boolean, owner: HandleOwner): ConnectionHandle =
    new ConnectionHandle(
      owner,
      socket,
      new NodeStream(socket, readable = true, writable = true),
      false,
      null,
      null,
      noDelay
    )

  /** Wraps a connected Node Unix `net.Socket` with caller-supplied `local`/`peer` paths (Node does not expose them). */
  def unix(socket: js.Dynamic, local: UnixAddress, peer: UnixAddress, owner: HandleOwner): ConnectionHandle =
    new ConnectionHandle(
      owner,
      socket,
      new NodeStream(socket, readable = true, writable = true),
      true,
      local,
      peer,
      false
    )
}

/** Listening IP or Unix stream socket handle. Because Node pushes incoming connections eagerly, unaccepted connections
  * are buffered here up to `Backlog` (excess connections are destroyed) and handed to waiting accepts in FIFO order.
  */
final class ListenerHandle private[node] (
    owner: HandleOwner,
    server: js.Dynamic,
    private[node] val unix: Boolean,
    private[node] val local: IpSocketAddress | UnixAddress,
    options: SocketOptions
) extends NodeHandle(if unix then "Unix listener" else "listener", owner)
    with WaitableHandle {
  private val arrived = scala.collection.mutable.ArrayDeque.empty[ConnectionHandle]

  /** Concurrent accepts queue in FIFO order. */
  override protected def queuesWaiters(read: Boolean): Boolean = true
  private val noDelay = options.get(SocketOption.NoDelay) != false
  private var failed: IOException | Null = null
  private var shut = false

  private val connected: js.Function1[js.Dynamic, Unit] = socket =>
    if shut || arrived.length >= ListenerHandle.Backlog then socket.destroy(): Unit
    else
      try {
        arrived.append(
          // What a listener accepts is its run's.
          if unix then ConnectionHandle.unix(socket, local.asInstanceOf[UnixAddress], UnixAddress(""), owner)
          else ConnectionHandle.ip(socket, noDelay, owner)
        )
        ready(read = true)
      } catch {
        case _: Exception => // gone before it was accepted: Node no longer has its addresses
          socket.on("error", NodeStream.ignore)
          socket.destroy(): Unit
      }

  /** Handles listener-level errors (e.g., `EMFILE`), failing the current waiting accept or storing it once for the next
    * accept.
    */
  private val errored: js.Function1[js.Dynamic, Unit] = failure => {
    failed = NodeErr.io(failure)
    ready(read = true)
  }

  server.on("connection", connected)
  server.on("error", errored)

  private[node] def kind: SocketOption.Kind =
    if unix then SocketOption.Kind.UnixListener else SocketOption.Kind.Listener

  /** Peeks up to `max` buffered incoming connections in arrival order (retained until `dropArrived`), or returns `null`
    * if none are buffered. Throws any stored listener error once.
    */
  private[node] def peekArrived(max: Int): Array[ConnectionHandle] | Null =
    if arrived.isEmpty then {
      val failure = failed
      failed = null
      if failure != null then throw failure
      null
    } else {
      val taken = new Array[ConnectionHandle](math.min(max, arrived.length))
      var i = 0
      while i < taken.length do {
        taken(i) = arrived(i)
        i += 1
      }
      taken
    }

  /** Removes the first `count` buffered connections after they have been accepted. */
  private[node] def dropArrived(count: Int): Unit = arrived.remove(0, count)

  /** Close hook installed by the opener (used by Unix listeners to unlink their socket path). */
  private[node] var closing: (() => Unit) => Unit = close => close()

  /** Destroys all buffered unaccepted connections and closes the listener; any late connection events are destroyed on
    * arrival.
    */
  protected def closeObject(): Boolean = {
    shut = true
    for connection <- arrived do connection.requestClose(): Unit
    arrived.clear()
    closing(() => server.close(): Unit)
    true
  }
}

private[node] object ListenerHandle {
  inline val Backlog = 511
}

/** IP datagram socket handle wrapping a Node `dgram.Socket` (bound or connected).
  *
  * Because Node delivers incoming datagrams eagerly via `"message"` events, unreceived packets are buffered here up to
  * the socket's receive buffer size (`SO_RCVBUF`; excess packets are dropped) and served to waiting receives in FIFO
  * order.
  */
sealed abstract class DatagramHandle(name: String, owner: HandleOwner, socket: js.Dynamic, v6: Boolean)
    extends NodeHandle(name, owner)
    with WaitableHandle {

  /** Concurrent receives queue in FIFO order. */
  override protected def queuesWaiters(read: Boolean): Boolean = true

  private[node] val local: IpSocketAddress = {
    val bound = NodeErr.guard(socket.address())
    Addresses.reported(bound.address, bound.port)
  }
  private val packets = scala.collection.mutable.ArrayDeque.empty[DatagramHandle.Packet]
  private var held = 0
  private var capacity = receiveBufferSize()
  private var failed: IOException | Null = null

  private def receiveBufferSize(): Int =
    try socket.getRecvBufferSize().asInstanceOf[Int]
    catch case _: js.JavaScriptException => DatagramHandle.DefaultCapacity

  /** Buffers an arriving packet unless capacity is exceeded (dropping it if full), then notifies waiting receives. */
  private val arrived: js.Function2[Uint8Array, js.Dynamic, Unit] = (message, sender) => {
    val packet = new DatagramHandle.Packet(message, sender)
    if held + packet.cost <= capacity then {
      packets.append(packet)
      held += packet.cost
      ready(read = true)
    }
  }

  /** Handles socket `"error"` events, failing the waiting receive or storing it once for the next operation. On
    * unconnected sockets, per-packet ICMP/network errors (`PacketFates`) are ignored per `IpDatagrams.send`.
    */
  private val errored: js.Function1[js.Dynamic, Unit] = failure => {
    val code: Any = if NodeErr.failed(failure) then failure.code else null
    val ofAPacket = DatagramHandle.PacketFates.contains(code)
    if !(ofAPacket && kind == SocketOption.Kind.BoundDatagram) then {
      failed = NodeErr.io(failure)
      ready(read = true)
    }
  }

  socket.on("message", arrived)
  socket.on("error", errored)

  private[node] def kind: SocketOption.Kind

  /** Consumes and throws any pending socket-level error once. */
  private[node] def takeFailure(): Unit = {
    val failure = failed
    if failure != null then {
      failed = null
      throw failure
    }
  }

  /** Peeks the next buffered packet (retained until `dropPacket`), or returns `null` if empty. */
  private[node] def peekPacket(): DatagramHandle.Packet | Null =
    if packets.isEmpty then {
      takeFailure()
      null
    } else packets.head

  /** Removes the head buffered packet and updates the buffered byte count. */
  private[node] def dropPacket(): Unit = held -= packets.removeHead().cost

  /** Sends `packet` via Node's `socket.send` to `to` (or to the connected peer if `null`), invoking `sent` on
    * completion.
    */
  private[node] def send(packet: Uint8Array, to: IpSocketAddress | Null, sent: js.Function1[js.Dynamic, Unit]): Unit =
    NodeErr.guard {
      if to == null then socket.send(packet, sent)
      else socket.send(packet, to.port, hostOf(to.address), sent)
    }: Unit

  /** Sends the remaining bytes of `bufs` as one packet without advancing buffer positions; fast-paths a single
    * JS-accessible buffer in one copy/call.
    */
  private[node] def sendFrom(
      bufs: Array[ByteBuffer],
      to: IpSocketAddress | Null,
      sent: js.Function1[js.Dynamic, Unit]
  ): Unit =
    if bufs.length == 1 && bufs(0).hasArrayBuffer() then
      NodeErr.guard {
        val buf = bufs(0)
        NodeGlue.sendFrom(
          socket,
          buf.arrayBuffer(),
          buf.arrayBufferOffset() + buf.position(),
          buf.remaining(),
          if to == null then 0 else to.port,
          if to == null then js.undefined else hostOf(to.address),
          sent
        )
      }
    else send(NodeBuffer.copy(bufs, NodeBuffer.room(bufs)), to, sent)

  // A socket mostly sends to the address it last sent to, and hears from the one it last heard from: each is kept as
  // Node takes or gives it, text, beside what it is here, so that a packet costs no writing out or reading of one.

  private var lastSentTo: IpAddress | Null = null
  private var lastSentToHost: String = ""

  private def hostOf(address: IpAddress): String = {
    if !(lastSentTo eq address) && lastSentTo != address then {
      lastSentToHost = if v6 then Addresses.hostForIPv6(address) else Addresses.host(address)
      lastSentTo = address
    }
    lastSentToHost
  }

  private var lastSenderText: Any = null
  private var lastSenderPort: Any = null
  private var lastSender: IpSocketAddress | Null = null

  /** Decodes the sender `IpSocketAddress` from `packet.sender`. */
  private[node] def senderOf(packet: DatagramHandle.Packet): IpSocketAddress = {
    val text: Any = packet.sender.address
    val port: Any = packet.sender.port
    if lastSender == null || text != lastSenderText || port != lastSenderPort then {
      lastSender = Addresses.reported(text, port)
      lastSenderText = text
      lastSenderPort = port
    }
    lastSender.nn
  }

  private[node] def option(option: SocketOption[?]): Any = NodeErr.guard(option match {
    case SocketOption.ReceiveBuffer => socket.getRecvBufferSize().asInstanceOf[Int]
    case SocketOption.SendBuffer    => socket.getSendBufferSize().asInstanceOf[Int]
    case other                      => throw new IllegalArgumentException(s"This backend has no socket option $other")
  })

  private[node] def setOption(option: SocketOption[?], value: Any): Unit = NodeErr.guard(option match {
    case SocketOption.ReceiveBuffer =>
      socket.setRecvBufferSize(value.asInstanceOf[Int])
      capacity = receiveBufferSize()
    case SocketOption.SendBuffer => socket.setSendBufferSize(value.asInstanceOf[Int]): Unit
    case other                   => throw new IllegalArgumentException(s"This backend has no socket option $other")
  })

  protected def closeObject(): Boolean = {
    packets.clear()
    held = 0
    val closed: js.Function0[Unit] = () => completeClose()
    NodeErr.guard(socket.close(closed)): Unit
    false
  }
}

private[node] object DatagramHandle {

  /** Fallback buffered-packet byte cap when Node does not report `SO_RCVBUF`. */
  inline val DefaultCapacity = 262144

  /** Buffered datagram payload and raw Node sender info. */
  final class Packet(val bytes: Uint8Array, val sender: js.Dynamic) {

    /** Accounted buffer footprint (payload length plus 64-byte overhead so empty datagrams still count toward
      * capacity).
      */
    def cost: Int = bytes.length + 64
  }

  /** Error codes representing per-packet network failures ignored on unconnected datagram sockets. */
  val PacketFates: Set[Any] = Set("ECONNREFUSED", "ECONNRESET", "EHOSTUNREACH", "ENETUNREACH", "EHOSTDOWN")
}

final class BoundDatagramHandle private[node] (owner: HandleOwner, socket: js.Dynamic, v6: Boolean)
    extends DatagramHandle("bound datagram socket", owner, socket, v6) {
  private[node] def kind: SocketOption.Kind = SocketOption.Kind.BoundDatagram
}

final class ConnectedDatagramHandle private[node] (
    owner: HandleOwner,
    socket: js.Dynamic,
    v6: Boolean,
    private[node] val peer: IpSocketAddress
) extends DatagramHandle("connected datagram socket", owner, socket, v6) {
  private[node] def kind: SocketOption.Kind = SocketOption.Kind.ConnectedDatagram
}

/** Regular file handle wrapping a numeric fd accessed via Node's asynchronous `fs` callbacks. Supports both positional
  * I/O and stream-mode I/O (at `position`, one read and one write at a time). In-flight calls hold a work claim so
  * close waits for them and the fd cannot be reused underneath an active call.
  */
final class FileHandle private[node] (
    owner: HandleOwner,
    private[node] val fd: Int,
    path: String,
    private[node] val writable: Boolean
) extends NodeHandle(s"file $path", owner)
    with NodeReadable
    with NodeWritable {

  /** Current offset for stream-mode reads and writes. */
  private[node] var position = 0L
  private var reading = false
  private var writing = false

  /** Marks a stream read (`read = true`) or write (`read = false`) as active, rejecting a second concurrent one. */
  private[node] def beginStream(read: Boolean, op: AnyRef): Unit = {
    if (if read then reading else writing) then
      throw new IllegalArgumentException(
        s"An op ${if read then "reading" else "writing"}, as $op does, is already pending on its handle, $this"
      )
    if read then reading = true else writing = true
  }

  private[node] def endStream(read: Boolean): Unit = if read then reading = false else writing = false

  protected def closeObject(): Boolean = {
    val closed: js.Function1[js.Dynamic, Unit] = _ => completeClose()
    NodeErr.guard(Fs.close(fd, closed))
    false
  }
}
