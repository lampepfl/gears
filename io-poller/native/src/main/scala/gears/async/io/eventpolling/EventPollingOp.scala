package gears.async.io.eventpolling

import gears.async.Async
import gears.async.io.posix.{
  Descriptors,
  PosixDatagrams,
  PosixFiles,
  PosixReadOps,
  PosixResolver,
  PosixSockets,
  PosixWriteOps,
  SocketAddress,
  UnixBinding
}
import gears.async.io.shareable.{
  AbstractAcceptAllOp,
  AbstractAcceptOp,
  AbstractBlockingOp,
  AbstractBlockingValueOp,
  AbstractCloseOp,
  AbstractConnectOp,
  AbstractFilePooledReadOp,
  AbstractFileReadOp,
  AbstractFileSyncOp,
  AbstractFileWriteOp,
  AbstractGatherWriteOp,
  AbstractHandleCallOp,
  AbstractMakeDeadlineOp,
  AbstractMakePipeOp,
  AbstractMakeTimerOp,
  AbstractOpenFileOp,
  AbstractOpenOp,
  AbstractPooledReadOp,
  AbstractReadOp,
  AbstractReceiveOp,
  AbstractResolveOp,
  AbstractScatterReadOp,
  AbstractSendOp,
  AbstractWriteOp,
  BackendOp,
  HandleOwner,
  LendingPool,
  Worker
}
import gears.async.io.{Deadline, IpAddress, Received, Slot, SocketOption, SocketOptions}

import java.nio.ByteBuffer
import scala.concurrent.duration.FiniteDuration

/** Operation belonging to the Scala Native event-polling backend (see `BackendOp`). */
sealed trait EventPollingOp extends BackendOp[EventPoller]:

  /** Registers this operation on `worker`'s timer heap (see `EventPoller.Timer`). */
  protected final def holdTimer(worker: EventPoller): Unit = worker.addTimer(this)

/** [[EventPollingOp]] that waits for handle readiness on an [[EventPoller]]. */
sealed trait EventPollingReadinessOp extends EventPollingOp, BackendOp.Readiness[EventPoller]

/** [[EventPollingOp]] that completes synchronously without waiting on an [[EventPoller]]. */
sealed trait EventPollingImmediateOp extends EventPollingOp, BackendOp.Immediate[EventPoller]

/** [[EventPollingReadinessOp]] for byte-stream read operations (single, scatter, and pooled reads). */
sealed trait EventPollingReadableOp extends EventPollingReadinessOp

/** [[EventPollingReadinessOp]] for byte-stream write operations (single and gather writes). */
sealed trait EventPollingWritableOp extends EventPollingReadinessOp

/** [[EventPollingReadinessOp]] for accepting incoming stream connections on a listener. */
sealed trait EventPollingAcceptOp extends EventPollingReadinessOp

/** [[EventPollingOp]] whose blocking work runs off worker threads (regular files, DNS, and custom blocking calls). */
sealed trait EventPollingOffThreadOp extends EventPollingOp, BackendOp.OffThread[EventPoller]

/** [[EventPollingReadinessOp]] for sending or receiving datagram packets. */
sealed trait EventPollingDatagramOp extends EventPollingReadinessOp

/** [[EventPollingOp]] that initiates a stream connection and waits for it to complete on an [[EventPoller]]. */
sealed trait EventPollingConnectOp extends EventPollingOp, BackendOp.Connect[EventPoller]

/** [[EventPollingOp]] that waits for a relative duration on a worker's timer heap. */
sealed trait EventPollingTimerOp extends EventPollingOp, BackendOp.Timed[EventPoller]

/** [[EventPollingImmediateOp]] that creates an anonymous POSIX pipe. */
sealed trait EventPollingPipeOp extends EventPollingImmediateOp

/** [[EventPollingOp]] implementing [[Deadline]], waiting on a worker's timer heap until a resettable deadline. */
sealed trait EventPollingDeadlineOp extends EventPollingOp, BackendOp.Timed[EventPoller], Deadline

/** [[EventPollingOp]] that closes an [[EventPollingHandle]], waiting for in-flight work to finish. */
sealed trait EventPollingCloseOp extends EventPollingOp, BackendOp.Close[EventPoller]

private[eventpolling] final class EventPollingRead(handle: EventPollingWaitingReadable, buf: ByteBuffer)
    extends AbstractReadOp(handle, buf),
      EventPollingReadableOp,
      PosixReadOps[EventPollingWaitingReadable]

private[eventpolling] final class EventPollingWrite(handle: EventPollingWaitingWritable, buf: ByteBuffer)
    extends AbstractWriteOp(handle, buf),
      EventPollingWritableOp,
      PosixWriteOps[EventPollingWaitingWritable]

private[eventpolling] final class EventPollingScatterRead(handle: EventPollingWaitingReadable, bufs: Array[ByteBuffer])
    extends AbstractScatterReadOp(handle, bufs),
      EventPollingReadableOp,
      PosixReadOps[EventPollingWaitingReadable]

private[eventpolling] final class EventPollingPooledRead(
    handle: EventPollingWaitingReadable,
    pool: LendingPool,
    into: Slot[Received]
) extends AbstractPooledReadOp(handle, pool, into),
      EventPollingReadableOp,
      PosixReadOps[EventPollingWaitingReadable]

private[eventpolling] final class EventPollingGatherWrite(handle: EventPollingWaitingWritable, bufs: Array[ByteBuffer])
    extends AbstractGatherWriteOp(handle, bufs),
      EventPollingWritableOp,
      PosixWriteOps[EventPollingWaitingWritable]

private[eventpolling] final class EventPollingCloseHandle(handle: EventPollingHandle)
    extends AbstractCloseOp(handle)
    with EventPollingCloseOp

private[eventpolling] final class EventPollingMakePipe(
    readSlot: Slot[EventPollingReadable],
    writeSlot: Slot[EventPollingWritable]
) extends AbstractMakePipeOp(readSlot, writeSlot)
    with EventPollingPipeOpener
    with EventPollingPipeOp

private[eventpolling] final class EventPollingMakeTimer(duration: FiniteDuration)
    extends AbstractMakeTimerOp(duration)
    with EventPollingTimerOp

private[eventpolling] final class EventPollingMakeDeadline(initial: Long)
    extends AbstractMakeDeadlineOp(initial)
    with EventPollingDeadlineOp

// ---- Stream sockets

private[eventpolling] final class EventPollingConnect(
    address: SocketAddress,
    options: SocketOptions,
    into: Slot[EventPollingConnection]
) extends AbstractConnectOp(into),
      EventPollingConnectOp:
  protected def startConnect(owner: HandleOwner): EventPollingConnection =
    EventPollingSockets.startConnect(address, options, owner)
  protected def finishConnect(socket: EventPollingConnection): Boolean = EventPollingSockets.finishConnect(socket)

private[eventpolling] final class EventPollingListen(
    address: SocketAddress,
    options: SocketOptions,
    into: Slot[EventPollingListener]
) extends AbstractOpenOp(into),
      EventPollingImmediateOp:
  protected def open(owner: HandleOwner): EventPollingListener = EventPollingSockets.listen(address, options, owner)

private[eventpolling] final class EventPollingAccept(listener: EventPollingListener, into: Slot[EventPollingConnection])
    extends AbstractAcceptOp(listener, into),
      EventPollingAcceptOp:
  protected def accept(listener: EventPollingListener): EventPollingConnection | Null =
    EventPollingSockets.accept(listener)

private[eventpolling] final class EventPollingAcceptAll(
    listener: EventPollingListener,
    into: Slot[Array[EventPollingConnection]],
    max: Int
) extends AbstractAcceptAllOp(listener, into, max),
      EventPollingAcceptOp:
  protected def accept(listener: EventPollingListener): EventPollingConnection | Null =
    EventPollingSockets.accept(listener)

private[eventpolling] final class EventPollingShutdownOutput(connection: EventPollingConnection)
    extends AbstractHandleCallOp(connection),
      EventPollingImmediateOp:
  protected def call(connection: EventPollingConnection): Unit = PosixSockets.shutdownOutput(connection.fd)

// ---- Datagram sockets

/** Opens a datagram socket of `kind`, optionally bound to `local` and connected to `remote`, wrapping it via `make`. */
private[eventpolling] final class EventPollingOpenDatagram[D <: EventPollingDatagramSocket](
    local: SocketAddress | Null,
    remote: SocketAddress | Null,
    options: SocketOptions,
    kind: SocketOption.Kind,
    into: Slot[D]
)(make: (Int, Boolean, UnixBinding | Null, HandleOwner) => D)
    extends AbstractOpenOp(into),
      EventPollingImmediateOp:
  protected def open(owner: HandleOwner): D =
    EventPollingSockets.openDatagram(local, remote, options, kind, owner)(make)

private[eventpolling] final class EventPollingReceive[A <: AnyRef](
    socket: EventPollingDatagramSocket,
    buf: ByteBuffer,
    from: Slot[A] | Null
) extends AbstractReceiveOp(socket, buf, from),
      EventPollingDatagramOp:
  protected def receive(socket: EventPollingDatagramSocket, buf: ByteBuffer, from: Slot[A] | Null): Boolean =
    PosixDatagrams.receive(socket.fd, buf, from)

/** Sends a datagram packet to `to`, or to the connected peer when `to` is `null`. */
private[eventpolling] final class EventPollingSend(
    socket: EventPollingDatagramSocket,
    bufs: Array[ByteBuffer],
    to: SocketAddress | Null
) extends AbstractSendOp(socket, bufs, connected = to == null),
      EventPollingDatagramOp:
  protected def send(socket: EventPollingDatagramSocket, bufs: Array[ByteBuffer]): Boolean =
    PosixDatagrams.send(socket.fd, socket.ipv6, bufs, to)

// ---- Blocking code

private[eventpolling] final class EventPollingBlocking(body: () => Unit)
    extends AbstractBlockingOp(body),
      EventPollingOffThreadOp

private[eventpolling] final class EventPollingBlockingValue[A <: AnyRef](body: () => A, into: Slot[A])
    extends AbstractBlockingValueOp(body, into),
      EventPollingOffThreadOp

// ---- Regular files: `start` is the offset a positional op begins at, or negative for the file's stream position

private[eventpolling] final class EventPollingOpenFile(path: String, write: Boolean, into: Slot[EventPollingFile])
    extends AbstractOpenFileOp(path, write, into),
      EventPollingOffThreadOp:
  protected def openFile(path: String, write: Boolean, owner: HandleOwner): EventPollingFile =
    new EventPollingFile(Descriptors.openFile(path, write), owner)

private[eventpolling] final class EventPollingFileRead(file: EventPollingFile, bufs: Array[ByteBuffer], start: Long)
    extends AbstractFileReadOp(file, bufs, start),
      EventPollingOffThreadOp:
  protected def readAt(file: EventPollingFile, buf: ByteBuffer, offset: Long): Int =
    PosixFiles.readAt(file.fd, buf, offset)

private[eventpolling] final class EventPollingFileWrite(file: EventPollingFile, bufs: Array[ByteBuffer], start: Long)
    extends AbstractFileWriteOp(file, bufs, start),
      EventPollingOffThreadOp:
  protected def writeAt(file: EventPollingFile, buf: ByteBuffer, offset: Long): Int =
    PosixFiles.writeAt(file.fd, buf, offset)

private[eventpolling] final class EventPollingFilePooledRead(
    file: EventPollingFile,
    pool: LendingPool,
    into: Slot[Received]
) extends AbstractFilePooledReadOp(file, pool, into),
      EventPollingOffThreadOp:
  protected def readAt(file: EventPollingFile, buf: ByteBuffer, offset: Long): Int =
    PosixFiles.readAt(file.fd, buf, offset)

private[eventpolling] final class EventPollingFileSync(file: EventPollingFile)
    extends AbstractFileSyncOp(file),
      EventPollingOffThreadOp:
  protected def sync(file: EventPollingFile): Unit = PosixFiles.sync(file.fd)

// ---- Name resolution

/** Blocking host resolution via POSIX `getaddrinfo`, executed off worker threads (as in libuv and Tokio). */
private[eventpolling] final class EventPollingResolve(host: String, into: Slot[List[IpAddress]])
    extends AbstractResolveOp(host, into),
      EventPollingOffThreadOp:
  protected def lookup(host: String): List[IpAddress] = PosixResolver.lookup(host) match
    case Right(addresses) => addresses
    case Left(error)      => throw new java.io.IOException(s"Failed to resolve $host: $error")

// ---- FIFOs

/** Non-blocking open of the FIFO at `path` (without waiting for the peer end), wrapping its fd via `make`. */
private[eventpolling] final class EventPollingOpenFifo[K <: EventPollingHandle](
    path: String,
    write: Boolean,
    into: Slot[K]
)(
    make: (Int, HandleOwner) => K
) extends AbstractOpenOp(into),
      EventPollingImmediateOp:
  gears.async.io.shareable.Checks.checkPath(path)
  protected def open(owner: HandleOwner): K =
    val fd = Descriptors.openFifo(path, write)
    try make(fd, owner)
    catch
      case failure: Throwable =>
        Descriptors.closeHandle(fd)
        throw failure
