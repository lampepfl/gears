package gears.async.io.nio

import gears.async.Async
import gears.async.io.Deadline
import gears.async.io.IpAddress
import gears.async.io.IpSocketAddress
import gears.async.io.Received
import gears.async.io.Slot
import gears.async.io.SocketOption
import gears.async.io.SocketOptions
import gears.async.io.shareable.AbstractAcceptAllOp
import gears.async.io.shareable.AbstractAcceptOp
import gears.async.io.shareable.AbstractBlockingOp
import gears.async.io.shareable.AbstractBlockingValueOp
import gears.async.io.shareable.AbstractCloseOp
import gears.async.io.shareable.AbstractConnectOp
import gears.async.io.shareable.AbstractFilePooledReadOp
import gears.async.io.shareable.AbstractFileReadOp
import gears.async.io.shareable.AbstractFileSyncOp
import gears.async.io.shareable.AbstractFileWriteOp
import gears.async.io.shareable.AbstractGatherWriteOp
import gears.async.io.shareable.AbstractHandleCallOp
import gears.async.io.shareable.AbstractMakeDeadlineOp
import gears.async.io.shareable.AbstractMakePipeOp
import gears.async.io.shareable.AbstractMakeTimerOp
import gears.async.io.shareable.AbstractOpenFileOp
import gears.async.io.shareable.AbstractOpenOp
import gears.async.io.shareable.AbstractPooledReadOp
import gears.async.io.shareable.AbstractReadOp
import gears.async.io.shareable.AbstractReceiveOp
import gears.async.io.shareable.AbstractResolveOp
import gears.async.io.shareable.AbstractScatterReadOp
import gears.async.io.shareable.AbstractSendOp
import gears.async.io.shareable.AbstractWriteOp
import gears.async.io.shareable.BackendOp
import gears.async.io.shareable.HandleOwner
import gears.async.io.shareable.LendingPool
import gears.async.io.shareable.Moved
import gears.async.io.shareable.Worker

import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.Pipe
import scala.concurrent.duration.FiniteDuration

/** Operation belonging to the NIO backend (see `BackendOp`). */
sealed trait NioOp extends BackendOp[NioPoller]:

  /** Registers this operation on `worker`'s timer heap (see `NioPoller.Timer`). */
  protected final def holdTimer(worker: NioPoller): Unit = worker.addTimer(this)

sealed trait NioReadinessOp extends NioOp, BackendOp.Readiness[NioPoller]

sealed trait NioImmediateOp extends NioOp, BackendOp.Immediate[NioPoller]

sealed trait NioOffThreadOp extends NioOp, BackendOp.OffThread[NioPoller]

sealed trait NioConnectOp extends NioOp, BackendOp.Connect[NioPoller]

sealed trait NioTimerOp extends NioOp, BackendOp.Timed[NioPoller]

sealed trait NioDeadlineOp extends NioOp, BackendOp.Timed[NioPoller], Deadline

sealed trait NioCloseOp extends NioOp, BackendOp.Close[NioPoller]

/** Mixin providing non-blocking stream read calls over JDK channels (`0` maps to `Moved.Blocked`, `-1` maps to
  * `Moved.EndOfStream`).
  */
trait NioReadOps[H <: NioReadable]:
  protected final def readHandle(handle: H, buf: ByteBuffer): Moved = NioReadOps.read(handle.reads.read(buf).toLong)
  protected final def readvHandle(handle: H, bufs: Array[ByteBuffer]): Moved = NioReadOps.read(handle.reads.read(bufs))

object NioReadOps:
  private[nio] def read(count: Long): Moved =
    if count > 0 then Moved.of(count) else if count == 0 then Moved.Blocked else Moved.EndOfStream

/** Mixin providing non-blocking stream write calls over JDK channels (`0` maps to `Moved.Blocked`). */
trait NioWriteOps[H <: NioWritable]:
  protected final def writeHandle(handle: H, buf: ByteBuffer): Moved =
    NioWriteOps.written(handle.writes.write(buf).toLong)
  protected final def writevHandle(handle: H, bufs: Array[ByteBuffer]): Moved =
    NioWriteOps.written(handle.writes.write(bufs))

object NioWriteOps:
  private[nio] def written(count: Long): Moved = if count == 0 then Moved.Blocked else Moved.of(count)

private[nio] final class NioRead(handle: NioChannelReadable, buf: ByteBuffer)
    extends AbstractReadOp(handle, buf),
      NioReadinessOp,
      NioReadOps[NioChannelReadable]

private[nio] final class NioWrite(handle: NioChannelWritable, buf: ByteBuffer)
    extends AbstractWriteOp(handle, buf),
      NioReadinessOp,
      NioWriteOps[NioChannelWritable]

private[nio] final class NioScatterRead(handle: NioChannelReadable, bufs: Array[ByteBuffer])
    extends AbstractScatterReadOp(handle, bufs),
      NioReadinessOp,
      NioReadOps[NioChannelReadable]

private[nio] final class NioPooledRead(handle: NioChannelReadable, pool: LendingPool, into: Slot[Received])
    extends AbstractPooledReadOp(handle, pool, into),
      NioReadinessOp,
      NioReadOps[NioChannelReadable]

private[nio] final class NioGatherWrite(handle: NioChannelWritable, bufs: Array[ByteBuffer])
    extends AbstractGatherWriteOp(handle, bufs),
      NioReadinessOp,
      NioWriteOps[NioChannelWritable]

private[nio] final class NioCloseHandle(handle: NioHandle) extends AbstractCloseOp(handle) with NioCloseOp

private[nio] final class NioMakePipe(readSlot: Slot[NioReadable], writeSlot: Slot[NioWritable])
    extends AbstractMakePipeOp(readSlot, writeSlot),
      NioImmediateOp:
  protected def pipe(owner: HandleOwner): (NioReadable, NioWritable) =
    val pipe = Pipe.open()
    try (new PipeRead(pipe.source(), owner), new PipeWrite(pipe.sink(), owner))
    catch
      case failure: Throwable =>
        try pipe.source().close()
        finally pipe.sink().close()
        throw failure

private[nio] final class NioMakeTimer(duration: FiniteDuration) extends AbstractMakeTimerOp(duration) with NioTimerOp

private[nio] final class NioMakeDeadline(initial: Long) extends AbstractMakeDeadlineOp(initial) with NioDeadlineOp

// ---- Stream sockets

private[nio] final class NioConnect(address: SocketAddress, options: SocketOptions, into: Slot[NioConnection])
    extends AbstractConnectOp(into),
      NioConnectOp:
  protected def startConnect(owner: HandleOwner): NioConnection = NioSockets.startConnect(address, options, owner)
  protected def finishConnect(socket: NioConnection): Boolean = NioSockets.finishConnect(socket)

private[nio] final class NioListen(address: SocketAddress, options: SocketOptions, into: Slot[NioListener])
    extends AbstractOpenOp(into),
      NioImmediateOp:
  protected def open(owner: HandleOwner): NioListener = NioSockets.listen(address, options, owner)

private[nio] final class NioAccept(listener: NioListener, into: Slot[NioConnection])
    extends AbstractAcceptOp(listener, into),
      NioReadinessOp:
  protected def accept(listener: NioListener): NioConnection | Null = NioSockets.accept(listener)

private[nio] final class NioAcceptAll(listener: NioListener, into: Slot[Array[NioConnection]], max: Int)
    extends AbstractAcceptAllOp(listener, into, max),
      NioReadinessOp:
  protected def accept(listener: NioListener): NioConnection | Null = NioSockets.accept(listener)

private[nio] final class NioShutdownOutput(connection: NioConnection)
    extends AbstractHandleCallOp(connection),
      NioImmediateOp:
  protected def call(connection: NioConnection): Unit = connection.socket.shutdownOutput(): Unit

// ---- Datagram sockets

/** Opens a datagram socket of `kind`, optionally bound to `local` and connected to `remote`, wrapping it via `make`. */
private[nio] final class NioOpenDatagram[D <: NioDatagramSocket](
    local: IpSocketAddress | Null,
    remote: IpSocketAddress | Null,
    options: SocketOptions,
    kind: SocketOption.Kind,
    into: Slot[D]
)(make: (DatagramChannel, HandleOwner) => D)
    extends AbstractOpenOp(into),
      NioImmediateOp:
  protected def open(owner: HandleOwner): D = NioDatagrams.open(local, remote, options, kind, owner)(make)

private[nio] final class NioReceive[A <: AnyRef](socket: NioDatagramSocket, buf: ByteBuffer, from: Slot[A] | Null)
    extends AbstractReceiveOp(socket, buf, from),
      NioReadinessOp:
  protected def receive(socket: NioDatagramSocket, buf: ByteBuffer, from: Slot[A] | Null): Boolean =
    NioDatagrams.receive(socket.datagrams, buf, from)

/** Sends a datagram packet to `to`, or to the connected peer when `to` is `null`. */
private[nio] final class NioSend(socket: NioDatagramSocket, bufs: Array[ByteBuffer], to: IpSocketAddress | Null)
    extends AbstractSendOp(socket, bufs, connected = to == null),
      NioReadinessOp:
  protected def send(socket: NioDatagramSocket, bufs: Array[ByteBuffer]): Boolean =
    NioDatagrams.send(socket.datagrams, bufs, to)

// ---- Blocking code

private[nio] final class NioBlocking(body: () => Unit) extends AbstractBlockingOp(body), NioOffThreadOp

private[nio] final class NioBlockingValue[A <: AnyRef](body: () => A, into: Slot[A])
    extends AbstractBlockingValueOp(body, into),
      NioOffThreadOp

// ---- Regular files: `start` is the offset a positional op begins at, or negative for the file's stream position

private[nio] final class NioOpenFile(path: String, write: Boolean, into: Slot[NioFile])
    extends AbstractOpenFileOp(path, write, into),
      NioOffThreadOp:
  protected def openFile(path: String, write: Boolean, owner: HandleOwner): NioFile = NioFiles.open(path, write, owner)

private[nio] final class NioFileRead(file: NioFile, bufs: Array[ByteBuffer], start: Long)
    extends AbstractFileReadOp(file, bufs, start),
      NioOffThreadOp:
  protected def readAt(file: NioFile, buf: ByteBuffer, offset: Long): Int = NioFiles.readAt(file, buf, offset)

private[nio] final class NioFileWrite(file: NioFile, bufs: Array[ByteBuffer], start: Long)
    extends AbstractFileWriteOp(file, bufs, start),
      NioOffThreadOp:
  protected def writeAt(file: NioFile, buf: ByteBuffer, offset: Long): Int = NioFiles.writeAt(file, buf, offset)

private[nio] final class NioFilePooledRead(file: NioFile, pool: LendingPool, into: Slot[Received])
    extends AbstractFilePooledReadOp(file, pool, into),
      NioOffThreadOp:
  protected def readAt(file: NioFile, buf: ByteBuffer, offset: Long): Int = NioFiles.readAt(file, buf, offset)

private[nio] final class NioFileSync(file: NioFile) extends AbstractFileSyncOp(file), NioOffThreadOp:
  protected def sync(file: NioFile): Unit = NioFiles.sync(file)

// ---- Name resolution

/** Blocking host resolution using JDK `InetAddress.getAllByName`, run off worker threads. Unknown hosts throw
  * `UnknownHostException` (an `IOException`).
  */
private[nio] final class NioResolve(host: String, into: Slot[List[IpAddress]])
    extends AbstractResolveOp(host, into),
      NioOffThreadOp:
  protected def lookup(host: String): List[IpAddress] =
    java.net.InetAddress.getAllByName(host).toList.map(NioAddresses.ip).distinct
