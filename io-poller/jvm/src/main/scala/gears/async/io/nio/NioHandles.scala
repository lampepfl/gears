package gears.async.io.nio

import gears.async.io.SocketOption
import gears.async.io.SocketOptions
import gears.async.io.shareable.AbstractBaseHandle
import gears.async.io.shareable.AbstractReadinessHandle
import gears.async.io.shareable.BaseHandle
import gears.async.io.shareable.BaseReadableHandle
import gears.async.io.shareable.BaseWritableHandle
import gears.async.io.shareable.FilePosition
import gears.async.io.shareable.HandleOwner
import gears.async.io.shareable.HandleState

import java.nio.channels.DatagramChannel
import java.nio.channels.FileChannel
import java.nio.channels.GatheringByteChannel
import java.nio.channels.NetworkChannel
import java.nio.channels.Pipe
import java.nio.channels.ScatteringByteChannel
import java.nio.channels.SelectableChannel
import java.nio.channels.SelectionKey
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

sealed trait NioHandle extends BaseHandle

/** Stream-readable NIO handle exposing its `ScatteringByteChannel`. */
sealed trait NioReadable extends NioHandle, BaseReadableHandle:
  def reads: ScatteringByteChannel

/** Stream-writable NIO handle exposing its `GatheringByteChannel`. */
sealed trait NioWritable extends NioHandle, BaseWritableHandle:
  def writes: GatheringByteChannel

/** Selectable stream handle (a pipe end or socket connection, not a file). */
private[nio] type NioChannelReadable = NioReadable & NioChannelHandle
private[nio] type NioChannelWritable = NioWritable & NioChannelHandle

/** Base handle wrapping a non-blocking `SelectableChannel` monitored by a worker's `Selector`. Operations are attempted
  * immediately and wait for selector readiness if they would block.
  */
abstract class NioChannelHandle(val channel: SelectableChannel, owner: HandleOwner)
    extends AbstractBaseHandle(owner),
      NioHandle,
      AbstractReadinessHandle:
  type Source = NioPoller
  channel.configureBlocking(false)

  /** Returns the `SelectionKey` interest op for read (`read = true`) or write (`read = false`) waiters. */
  private[nio] def interest(read: Boolean): Int

  /** Set of pollers this channel has been registered with; each holds a `SelectionKey` that must be cancelled and
    * flushed before closing completes. Because registration only occurs under a handle work claim (which close waits
    * for), no new pollers can be added once closing begins.
    */
  private val pollers = java.util.concurrent.ConcurrentHashMap.newKeySet[NioPoller]()

  private[nio] def registeredWith(poller: NioPoller): Unit = pollers.add(poller): Unit

  /** Remaining count of pollers that have not yet flushed this channel's cancelled `SelectionKey`. */
  private val releasing = new java.util.concurrent.atomic.AtomicInteger(0)

  /** Called by `poller` after flushing this channel's key from its selector; completes handle closure once all pollers
    * have done so.
    */
  private[nio] def releasedBy(poller: NioPoller): Unit =
    if releasing.decrementAndGet() == 0 then
      if !compareAndSetState(HandleState.ClosingState, HandleState.ClosedState) then
        throw new IllegalStateException("Concurrent cleanup detected")
      completeClose()

  /** Arms `listener`'s selector interest for this channel when an operation begins waiting (see `NioPoller.arm`). */
  override def waiterWaits(read: Boolean, listener: NioPoller): Unit = listener.arm(this, read)

  /** Hook run during close while the channel is still open to clean up external resources (e.g., Unix socket files). */
  protected def beforeChannelCloses(): Unit = ()

  /** Closes the underlying channel. On the JVM, a channel registered with a `Selector` only releases its OS file
    * descriptor and port after the selector processes key cancellation on its next `select`; therefore handles that
    * were ever registered complete asynchronously via `NioPoller.release`, while unregistered handles complete
    * immediately.
    */
  final def cleanup()(using ClosePermit): Boolean =
    try beforeChannelCloses()
    finally channel.close()
    val registered = pollers.toArray(new Array[NioPoller](0))
    if registered.isEmpty then
      if !compareAndSetState(HandleState.ClosingState, HandleState.ClosedState) then
        throw new IllegalStateException("Concurrent cleanup detected")
      true
    else
      releasing.set(registered.length)
      registered.foreach(_.release(this))
      false

final class PipeRead(source: Pipe.SourceChannel, owner: HandleOwner)
    extends NioChannelHandle(source, owner),
      NioReadable:
  def reads: ScatteringByteChannel = source
  private[nio] def interest(read: Boolean): Int = SelectionKey.OP_READ

final class PipeWrite(sink: Pipe.SinkChannel, owner: HandleOwner) extends NioChannelHandle(sink, owner), NioWritable:
  def writes: GatheringByteChannel = sink
  private[nio] def interest(read: Boolean): Int = SelectionKey.OP_WRITE

/** Socket handle exposing its `NetworkChannel` for querying/setting socket options and addresses. */
sealed trait NioSocket extends NioHandle:
  def network: NetworkChannel

  /** Socket kind used to validate applicable `SocketOption`s. */
  def kind: SocketOption.Kind

/** Connected IP or Unix stream socket allowing one concurrent read and write. While connecting, write waiters monitor
  * `OP_CONNECT` until the connection completes.
  */
final class NioConnection(private[nio] val socket: SocketChannel, val kind: SocketOption.Kind, owner: HandleOwner)
    extends NioChannelHandle(socket, owner),
      NioReadable,
      NioWritable,
      NioSocket:
  def reads: ScatteringByteChannel = socket
  def writes: GatheringByteChannel = socket
  def network: NetworkChannel = socket
  private[nio] def interest(read: Boolean): Int =
    if read then SelectionKey.OP_READ else SelectionKey.OP_WRITE | SelectionKey.OP_CONNECT

/** Listening IP or Unix stream socket whose concurrent accepts are queued in order. Unix listeners unlink their bound
  * socket file on close.
  */
final class NioListener(
    private[nio] val server: ServerSocketChannel,
    val kind: SocketOption.Kind,
    private[nio] val accepting: SocketOptions,
    bound: UnixBinding | Null,
    owner: HandleOwner
) extends NioChannelHandle(server, owner),
      NioSocket:
  def network: NetworkChannel = server
  private[nio] def interest(read: Boolean): Int = SelectionKey.OP_ACCEPT
  override protected def queuesWaiters(read: Boolean): Boolean = true
  override protected def beforeChannelCloses(): Unit = if bound != null then bound.remove()

/** IP datagram socket whose concurrent receives and sends are each queued in order. */
sealed abstract class NioDatagramSocket(
    private[nio] val datagrams: DatagramChannel,
    val kind: SocketOption.Kind,
    owner: HandleOwner
) extends NioChannelHandle(datagrams, owner),
      NioSocket:
  def network: NetworkChannel = datagrams
  private[nio] def interest(read: Boolean): Int = if read then SelectionKey.OP_READ else SelectionKey.OP_WRITE
  override protected def queuesWaiters(read: Boolean): Boolean = true

final class NioBoundDatagram(datagrams: DatagramChannel, owner: HandleOwner)
    extends NioDatagramSocket(datagrams, SocketOption.Kind.BoundDatagram, owner)

final class NioConnectedDatagram(datagrams: DatagramChannel, owner: HandleOwner)
    extends NioDatagramSocket(datagrams, SocketOption.Kind.ConnectedDatagram, owner)

/** Regular file handle supporting both positional and stream-positioned I/O. File operations run off worker threads
  * (never on a `Selector`), so closing completes synchronously when the channel closes.
  */
final class NioFile(private[nio] val file: FileChannel, owner: HandleOwner)
    extends AbstractBaseHandle(owner),
      NioReadable,
      NioWritable,
      FilePosition:

  def reads: ScatteringByteChannel = file
  def writes: GatheringByteChannel = file

  final def cleanup()(using ClosePermit): Boolean =
    file.close()
    if !compareAndSetState(HandleState.ClosingState, HandleState.ClosedState) then
      throw new IllegalStateException("Concurrent cleanup detected")
    true
