package gears.async.io
package posix

import gears.async.io.shareable.BaseHandle
import gears.async.io.shareable.Checks
import gears.async.io.shareable.HandleOwner

import java.io.IOException
import java.nio.charset.StandardCharsets
import scala.scalanative.unsafe.*

import Sockets.Flavor
import Sockets.Transport

/** Union of IP and Unix socket address types accepted by POSIX socket calls. */
type SocketAddress = IpSocketAddress | UnixAddress

/** Interface exposed by POSIX socket handles for querying socket options and addresses. */
trait PosixSocket extends BaseHandle {
  def fd: Int

  /** Socket kind used to validate applicable `SocketOption`s. */
  def kind: SocketOption.Kind

  /** Whether this handle wraps a dual-stack IPv6 socket. */
  def ipv6: Boolean
}

/** Extension of `PosixSocket` for listeners, storing the options to inherit onto accepted connections. */
trait PosixListener extends PosixSocket {
  def accepting: SocketOptions
}

/** Tracks a bound Unix socket file so it is unlinked on close only if the path still refers to the same inode (leaving
  * any newer socket at that path intact).
  */
final class UnixBinding(val path: String, file: PosixFileOps.FileId) {
  def remove(): Unit = Zone.acquire { implicit z =>
    PosixFileOps.unlinkIfStill(toCString(path, StandardCharsets.UTF_8), file)
  }
}

/** Shared non-blocking POSIX socket creation/accept/connect logic parameterized by backend handle factories
  * (`makeConnection`, etc.). Sockets are configured so writes to a closed peer fail with `EPIPE` rather than raising
  * `SIGPIPE`.
  */
trait PosixSocketOpener {
  type Connection <: PosixSocket
  type Listener <: PosixListener

  def makeConnection(fd: Int, kind: SocketOption.Kind, ipv6: Boolean, owner: HandleOwner): Connection
  def makeListener(
      fd: Int,
      kind: SocketOption.Kind,
      ipv6: Boolean,
      accepting: SocketOptions,
      bound: UnixBinding | Null,
      owner: HandleOwner
  ): Listener

  /** Opens a non-blocking stream socket and initiates a connection to `address` (complete via `finishConnect`). */
  final def startConnect(address: SocketAddress, options: SocketOptions, owner: HandleOwner): Connection = {
    val kind = if isIp(address) then SocketOption.Kind.Connection else SocketOption.Kind.UnixConnection
    val ipv6 = flavorOf(address) == Flavor.IPv6
    val fd = socketFor(address, Transport.Stream) { fd =>
      applyOptions(fd, ipv6, options, kind)
      connectTo(fd, address)
    }
    handleOf(fd)(makeConnection(fd, kind, ipv6, owner))
  }

  /** Returns `true` if `socket` finished connecting, `false` if still in progress, or throws on failure. */
  final def finishConnect(socket: Connection): Boolean = {
    PosixSockets.checkConnect(socket.fd)
    PosixSockets.isConnected(socket.fd)
  }

  /** Opens a non-blocking listening socket bound to `address`. IP listeners enable `SO_REUSEADDR` so ports in
    * `TIME_WAIT` can be reused (see `IpStreams.listen`); Unix listeners unlink any stale socket file at the path first.
    */
  final def listen(address: SocketAddress, options: SocketOptions, owner: HandleOwner): Listener = {
    val ip = isIp(address)
    val kind = if ip then SocketOption.Kind.Listener else SocketOption.Kind.UnixListener
    val ipv6 = flavorOf(address) == Flavor.IPv6
    var bound: UnixBinding | Null = null
    val fd = socketFor(address, Transport.Stream) { fd =>
      if ip then PosixSockets.setReuseAddress(fd)
      applyOptions(fd, ipv6, options, kind) // before binding and listening (see `SocketOption`)
      bound = bindTo(fd, address)
      try PosixSockets.listen(fd, PosixSockets.maxConnections)
      catch
        case failure: Throwable =>
          if bound != null then bound.nn.remove()
          throw failure
    }
    handleOf(fd, bound)(makeListener(fd, kind, ipv6, options, bound, owner))
  }

  /** Accepts one pending connection on `listener`, applies inherited connection options, and returns a handle owned by
    * `listener`'s run—or `null` if none is pending.
    */
  final def accept(listener: Listener): Connection | Null = {
    val fd = NonBlocking.accept(listener.fd)
    if fd < 0 then null else adopt(listener, fd)
  }

  /** Wraps `fd`, a non-blocking connection accepted on `listener` by any means, as `accept` does: applies inherited
    * connection options, and returns a handle owned by `listener`'s run.
    */
  final def adopt(listener: Listener, fd: Int): Connection = {
    // A connection its client reset at once refuses options (EINVAL on macOS): it is delivered all the same, and
    // its first read fails, as a reset connection's does, rather than failing the accept.
    try
      for p <- SocketOption.accepted(listener.accepting, listener.kind) do
        PosixSocketOptions.set(fd, listener.ipv6, p.opt, p.value)
    catch case _: IOException => ()
    val kind = if listener.kind.unix then SocketOption.Kind.UnixConnection else SocketOption.Kind.Connection
    handleOf(fd)(makeConnection(fd, kind, listener.ipv6, listener.owner))
  }

  /** Opens a non-blocking datagram socket of `kind`, optionally bound to `local` and connected to `remote`, passing the
    * fd, IPv6 flag, and optional `UnixBinding` to `make`.
    */
  final def openDatagram[D](
      local: SocketAddress | Null,
      remote: SocketAddress | Null,
      options: SocketOptions,
      kind: SocketOption.Kind,
      owner: HandleOwner
  )(make: (Int, Boolean, UnixBinding | Null, HandleOwner) => D): D = {
    val either = if local != null then local else remote
    if either == null then throw new IllegalArgumentException("A datagram socket needs a local or a remote address")
    val ipv6 = flavorOf(either) == Flavor.IPv6
    var bound: UnixBinding | Null = null
    val fd = socketFor(either, Transport.Datagram) { fd =>
      applyOptions(fd, ipv6, options, kind)
      if local != null then bound = bindTo(fd, local)
      try if remote != null then connectTo(fd, remote) // assigns an IP socket an ephemeral local port
      catch
        case failure: Throwable =>
          if bound != null then bound.nn.remove()
          throw failure
    }
    handleOf(fd, bound)(make(fd, ipv6, bound, owner))
  }

  /** Queries the local (`peer = false`) or remote (`peer = true`) address of `socket` under a work claim so closed
    * handles fail cleanly.
    */
  final def addressOf(socket: PosixSocket, peer: Boolean): SocketAddress = {
    socket.claimWork()
    try PosixSockets.addressOf(socket.fd, peer)
    finally socket.releaseWork()
  }

  // ---- what the openers share

  protected final def isIp(address: SocketAddress): Boolean = address.isInstanceOf[IpSocketAddress]

  protected final def flavorOf(address: SocketAddress): Flavor = address match {
    case UnixAddress(_)      => Flavor.Unix
    case ip: IpSocketAddress =>
      ip.address.protocol match {
        case Protocol.IPv4 => Flavor.IPv4
        case Protocol.IPv6 => Flavor.IPv6
      }
  }

  /** Applies opening `options` for `kind` to `fd` before binding (see `SocketOption.opening`). */
  protected final def applyOptions(fd: Int, ipv6: Boolean, options: SocketOptions, kind: SocketOption.Kind): Unit =
    for p <- SocketOption.opening(options, kind) do PosixSocketOptions.set(fd, ipv6, p.opt, p.value)

  /** Opens a non-blocking socket for `address`/`transport`, runs `setup`, and closes the fd if `setup` throws. */
  protected final def socketFor(address: SocketAddress, transport: Transport)(setup: Int => Unit): Int = {
    val flavor = flavorOf(address)
    val fd = PosixSockets.open(flavor, transport)
    try {
      Descriptors.setNonBlocking(fd)
      if flavor == Flavor.IPv6 then PosixSockets.setDualStack(fd)
      setup(fd)
      fd
    } catch {
      case t: Throwable =>
        scala.scalanative.posix.unistd.close(fd)
        throw t
    }
  }

  /** Constructs a handle for `fd` via `make`; if construction throws, closes `fd` and removes `bound` if non-null. */
  protected final def handleOf[H](fd: Int, bound: UnixBinding | Null = null)(make: => H): H =
    try make
    catch {
      case t: Throwable =>
        if bound != null then bound.remove()
        scala.scalanative.posix.unistd.close(fd)
        throw t
    }

  /** Binds `fd` to `address`, returning a `UnixBinding` for Unix socket paths or `null` for IP addresses. */
  protected final def bindTo(fd: Int, address: SocketAddress): UnixBinding | Null = address match {
    case UnixAddress(path) =>
      Checks.unix(UnixAddress(path))
      new UnixBinding(path, PosixSockets.bindUnixAddr(fd, path, removeExisting = true))
    case ip: IpSocketAddress =>
      PosixSockets.bindIp(fd, ip)
      null
  }

  protected final def connectTo(fd: Int, address: SocketAddress): Unit = address match {
    case UnixAddress(path)   => PosixSockets.connectUnixAddr(fd, path)
    case ip: IpSocketAddress => PosixSockets.connectIp(fd, ip)
  }
}
