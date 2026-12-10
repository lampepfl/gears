package gears.async.io
package posix

import gears.async.io.shareable.IpAddresses

import java.nio.ByteBuffer
import scala.scalanative.posix.sys.socket
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Non-blocking datagram receive and send helpers over POSIX sockets. */
object PosixDatagrams {

  /** Attempts to receive one packet into `buf` (clearing first, flipping afterward, discarding excess bytes) and writes
    * the sender into `from` if non-null. Returns `true` if a packet was received.
    */
  def receive[A <: AnyRef](fd: Int, buf: ByteBuffer, from: Slot[A] | Null): Boolean = {
    buf.clear()
    if from == null then
      // Nobody wants the sender, as on a connected socket: no room is made for its address, and none is asked for.
      val received = NativeBuffer.staged(buf, copyIn = false, copyOut = true) { b =>
        val n = PosixSockets.receiveDatagram(fd, NativeBuffer.atPosition(b), b.remaining(), null, null)
        if n > 0 then NativeBuffer.advance(b, n)
        n
      }
      if received < 0 then false
      else {
        buf.flip()
        true
      }
    else {
      val sender = stackalloc[socket.sockaddr_storage]().asInstanceOf[Ptr[socket.sockaddr]]
      val senderLength = stackalloc[socket.socklen_t]()
      !senderLength = sizeOf[socket.sockaddr_storage].toUInt
      val received = NativeBuffer.staged(buf, copyIn = false, copyOut = true) { b =>
        val n = PosixSockets.receiveDatagram(fd, NativeBuffer.atPosition(b), b.remaining(), sender, senderLength)
        if n > 0 then NativeBuffer.advance(b, n)
        n
      }
      if received < 0 then false
      else {
        buf.flip()
        from.set(PosixSockets.decode(sender, !senderLength).asInstanceOf[A])
        true
      }
    }
  }

  /** Attempts to send the remaining bytes of `bufs` in order as one packet to `to` (or to the connected peer if `to` is
    * `null`), consuming them. Returns `true` if sent, or `false` if the socket had no space. Dual-stack IPv6 sockets
    * convert IPv4 destinations to IPv4-mapped IPv6 addresses.
    */
  def send(fd: Int, ipv6: Boolean, bufs: Array[ByteBuffer], to: SocketAddress | Null): Boolean = to match {
    case null                => sendTo(fd, bufs, null, 0.toUInt)
    case UnixAddress(path)   => PosixSockets.withUnixSocketAddr(path)(sendTo(fd, bufs, _, _))
    case ip: IpSocketAddress =>
      val target = if ipv6 then IpAddresses.mapped(ip) else ip
      PosixSockets.withIpSocketAddr(target)(sendTo(fd, bufs, _, _))
  }

  /** Uses `sendto` for single-buffer or empty packets (which `sendmsg` with zero iovecs rejects), and `sendmsg` to
    * gather multiple non-empty buffers.
    */
  private def sendTo(
      fd: Int,
      bufs: Array[ByteBuffer],
      destination: Ptr[socket.sockaddr],
      destinationLength: socket.socklen_t
  ): Boolean =
    if bufs.length == 1 || !bufs.exists(_.hasRemaining()) then
      NativeBuffer.staged(bufs(0), copyIn = true, copyOut = false) { buf =>
        val sent =
          PosixSockets.sendDatagram(fd, NativeBuffer.atPosition(buf), buf.remaining(), destination, destinationLength)
        if sent then buf.position(buf.limit()) // a datagram goes whole or not at all
        sent
      }
    else PosixSockets.sendDatagram(fd, bufs, destination, destinationLength)
}
