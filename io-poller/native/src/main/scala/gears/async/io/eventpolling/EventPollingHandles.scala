package gears.async.io.eventpolling

import gears.async.io.SocketOption
import gears.async.io.SocketOptions
import gears.async.io.posix.FifoWatcher
import gears.async.io.posix.PosixKernelHandle
import gears.async.io.posix.PosixListener
import gears.async.io.posix.PosixPipeOpener
import gears.async.io.posix.PosixSocket
import gears.async.io.posix.PosixSocketOpener
import gears.async.io.posix.UnixBinding
import gears.async.io.shareable.AbstractReadinessHandle
import gears.async.io.shareable.BaseHandle
import gears.async.io.shareable.BaseReadableHandle
import gears.async.io.shareable.BaseWritableHandle
import gears.async.io.shareable.FilePosition
import gears.async.io.shareable.HandleOwner

import scala.scalanative.meta.LinktimeInfo

/** Base trait for Scala Native I/O handles backed by a POSIX file descriptor ([[PosixKernelHandle]]).
  *
  * Serves as the `Handle` type for [[EventPollingHandles]], covering both readiness-polled handles
  * ([[EventPollingWaitable]]) and off-poller regular files ([[EventPollingFile]]).
  */
sealed trait EventPollingHandle extends PosixKernelHandle, BaseHandle

/** Native handle monitored by a worker's `EventPoller` (every handle type except regular files). */
sealed trait EventPollingWaitable extends EventPollingHandle, AbstractReadinessHandle:
  type Source = EventPoller

/** [[EventPollingHandle]] supporting byte-stream reads (pipe/FIFO read ends, stream connections, and regular files). */
sealed trait EventPollingReadable extends EventPollingHandle, BaseReadableHandle

/** [[EventPollingHandle]] supporting byte-stream writes (pipe/FIFO write ends, stream connections, and regular files).
  */
sealed trait EventPollingWritable extends EventPollingHandle, BaseWritableHandle

/** Pollable stream handle (a pipe end, FIFO end, or socket connection, not a regular file). */
private[eventpolling] type EventPollingWaitingReadable = EventPollingReadable & EventPollingWaitable
private[eventpolling] type EventPollingWaitingWritable = EventPollingWritable & EventPollingWaitable

/** Read end of an anonymous POSIX pipe, monitored for readability via [[EventPoller]]. */
final class PipeRead(fd: Int, owner: HandleOwner)
    extends PosixKernelHandle(fd, owner),
      EventPollingReadable,
      EventPollingWaitable

/** Write end of an anonymous POSIX pipe, monitored for writability via [[EventPoller]]. */
final class PipeWrite(fd: Int, owner: HandleOwner)
    extends PosixKernelHandle(fd, owner),
      EventPollingWritable,
      EventPollingWaitable

/** Regular file handle supporting positional and stream-positioned I/O. File operations run off worker threads (never
  * via the event poller, since OS pollers always report regular files as ready even when disk I/O would block).
  */
final class EventPollingFile(fd: Int, owner: HandleOwner)
    extends PosixKernelHandle(fd, owner),
      EventPollingReadable,
      EventPollingWritable,
      FilePosition

/** Native socket handle exposing POSIX socket options and addresses. */
sealed trait EventPollingSocket extends EventPollingHandle, PosixSocket

/** Connected IP or Unix stream socket allowing one concurrent read and write. */
final class EventPollingConnection(fd: Int, val kind: SocketOption.Kind, val ipv6: Boolean, owner: HandleOwner)
    extends PosixKernelHandle(fd, owner),
      EventPollingReadable,
      EventPollingWritable,
      EventPollingSocket,
      EventPollingWaitable

/** Listening IP or Unix stream socket whose concurrent accepts queue in order. Unix listeners unlink their bound socket
  * file on close.
  */
final class EventPollingListener(
    fd: Int,
    val kind: SocketOption.Kind,
    val ipv6: Boolean,
    val accepting: SocketOptions,
    bound: UnixBinding | Null,
    owner: HandleOwner
) extends PosixKernelHandle(fd, owner),
      EventPollingSocket,
      PosixListener,
      EventPollingWaitable:
  override protected def queuesWaiters(read: Boolean): Boolean = true
  override protected def beforeDescriptorCloses(): Unit = if bound != null then bound.remove()

/** IP or Unix datagram socket whose concurrent receives and sends each queue in order. Unix datagram sockets unlink
  * their bound socket file on close.
  */
sealed abstract class EventPollingDatagramSocket(
    fd: Int,
    val kind: SocketOption.Kind,
    val ipv6: Boolean,
    bound: UnixBinding | Null,
    owner: HandleOwner
) extends PosixKernelHandle(fd, owner),
      EventPollingSocket,
      EventPollingWaitable:
  override protected def queuesWaiters(read: Boolean): Boolean = true
  override protected def beforeDescriptorCloses(): Unit = if bound != null then bound.remove()

/** Bound (unconnected) IPv4/IPv6 UDP datagram socket handle. */
final class EventPollingBoundDatagram(fd: Int, ipv6: Boolean, owner: HandleOwner)
    extends EventPollingDatagramSocket(fd, SocketOption.Kind.BoundDatagram, ipv6, null, owner)

/** Connected IPv4/IPv6 UDP datagram socket handle associated with a fixed remote peer. */
final class EventPollingConnectedDatagram(fd: Int, ipv6: Boolean, owner: HandleOwner)
    extends EventPollingDatagramSocket(fd, SocketOption.Kind.ConnectedDatagram, ipv6, null, owner)

/** Bound (unconnected) Unix domain datagram socket handle; unlinks `bound` on close if non-null. */
final class EventPollingUnixBoundDatagram(fd: Int, bound: UnixBinding | Null, owner: HandleOwner)
    extends EventPollingDatagramSocket(fd, SocketOption.Kind.UnixBoundDatagram, false, bound, owner)

/** Connected Unix domain datagram socket handle; unlinks `bound` on close if non-null. */
final class EventPollingUnixConnectedDatagram(fd: Int, bound: UnixBinding | Null, owner: HandleOwner)
    extends EventPollingDatagramSocket(fd, SocketOption.Kind.UnixConnectedDatagram, false, bound, owner)

/** `PosixSocketOpener` implementation creating `EventPollingHandles` instances. */
object EventPollingSockets extends PosixSocketOpener:
  type Connection = EventPollingConnection
  type Listener = EventPollingListener

  def makeConnection(fd: Int, kind: SocketOption.Kind, ipv6: Boolean, owner: HandleOwner): EventPollingConnection =
    new EventPollingConnection(fd, kind, ipv6, owner)

  def makeListener(
      fd: Int,
      kind: SocketOption.Kind,
      ipv6: Boolean,
      accepting: SocketOptions,
      bound: UnixBinding | Null,
      owner: HandleOwner
  ): EventPollingListener = new EventPollingListener(fd, kind, ipv6, accepting, bound, owner)

/** Read end of a FIFO (stream-readable like a pipe). On macOS, neither `kqueue` nor `poll` reports EOF when a FIFO's
  * writer closes, so waiting reads also watch the descriptor with `select` via `FifoWatcher` and notify the handle's
  * listener. On other OSes the native event queue reports EOF directly.
  *
  * To avoid `FifoWatcher` overhead on fast reads (data readiness is still delivered by kqueue), the `select` watch is
  * armed only after a read has waited for `WatchAfterNanos`, bounding EOF detection latency by that delay.
  */
final class FifoRead(fd: Int, owner: HandleOwner)
    extends PosixKernelHandle(fd, owner),
      EventPollingReadable,
      EventPollingWaitable:

  /** Whether a delayed `WatchAfterNanos` check has been scheduled on the listener. */
  private val lookPending = new java.util.concurrent.atomic.AtomicBoolean(false)

  // On macOS alone, decided as the program is linked: elsewhere the watcher, and the `select` it calls, are not in it.
  override def waiterWaits(read: Boolean, listener: EventPoller): Unit =
    if LinktimeInfo.isMac then
      if read && lookPending.compareAndSet(false, true) then listener.runAfter(FifoRead.WatchAfterNanos, () => look())

  /** If a read is still waiting when the delayed check fires, registers this FIFO with `FifoWatcher` (macOS only). */
  private def look(): Unit =
    if LinktimeInfo.isMac then
      lookPending.set(false)
      if readiness(true).isWaitedOn then
        val open =
          try
            claimWork() // Block close until `watch` finishes so `fd` is not watched after `forget`/close.
            true
          catch case _: java.io.IOException => false
        if open then
          try FifoWatcher.watch(fd, this, () => tell())
          finally releaseWork()

  /** Called from `FifoWatcher`'s thread to report read readiness to the handle's current listener. */
  private def tell(): Unit =
    val listening = readiness(true).currentListener
    if listening != null then listening.reportLater(this, read = true)

  // Unregister from `FifoWatcher` before `fd` is closed so a future reused descriptor is not watched spuriously.
  override protected def beforeDescriptorCloses(): Unit = if LinktimeInfo.isMac then FifoWatcher.forget(fd)

object FifoRead:

  /** Delay before arming the macOS `FifoWatcher` `select` fallback for a waiting FIFO read. */
  inline val WatchAfterNanos = 1_000_000L

/** Write end of a FIFO (stream-writable like a pipe). */
final class FifoWrite(fd: Int, owner: HandleOwner)
    extends PosixKernelHandle(fd, owner),
      EventPollingWritable,
      EventPollingWaitable

trait EventPollingPipeOpener extends PosixPipeOpener[EventPollingReadable, EventPollingWritable]:
  final def makeReadableHandle(fd: Int, owner: HandleOwner): PipeRead = new PipeRead(fd, owner)
  final def makeWritableHandle(fd: Int, owner: HandleOwner): PipeWrite = new PipeWrite(fd, owner)
