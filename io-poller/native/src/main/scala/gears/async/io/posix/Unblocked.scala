package gears.async.io.posix

import scala.scalanative.posix.sys.socket
import scala.scalanative.unsafe.*

/** Non-`@blocking` extern declarations for syscalls known not to block (non-blocking I/O, non-waiting `kevent`, and
  * `ioctl` mode changes).
  *
  * Skipping `@blocking` avoids GC safepoint enter/exit overhead on syscalls that return immediately; blocking calls
  * (such as waiting `kevent`) continue using posixlib's `@blocking` bindings. Signatures match posixlib except `ioctl`,
  * which is declared variadic to match C.
  */
@extern
private[io] object Unblocked {
  def read(fildes: CInt, buf: CVoidPtr, nbyte: CSize): CInt = extern

  def write(fildes: CInt, buf: CVoidPtr, nbyte: CSize): CInt = extern

  def readv(fildes: CInt, iov: Ptr[scala.scalanative.posix.sys.uio.iovec], iovcnt: CInt): CSSize = extern

  def writev(fildes: CInt, iov: Ptr[scala.scalanative.posix.sys.uio.iovec], iovcnt: CInt): CSSize = extern

  def sendmsg(fd: CInt, message: Ptr[socket.msghdr], flags: CInt): CSSize = extern

  def accept(fd: CInt, address: Ptr[socket.sockaddr], addressLength: Ptr[socket.socklen_t]): CInt = extern

  def recvmsg(fd: CInt, message: Ptr[socket.msghdr], flags: CInt): CSSize = extern

  def recvfrom(
      fd: CInt,
      buffer: CVoidPtr,
      length: CSize,
      flags: CInt,
      address: Ptr[socket.sockaddr],
      addressLength: Ptr[socket.socklen_t]
  ): CSSize = extern

  def sendto(
      fd: CInt,
      buffer: CVoidPtr,
      length: CSize,
      flags: CInt,
      destination: Ptr[socket.sockaddr],
      destinationLength: socket.socklen_t
  ): CSSize = extern

  def ioctl(fd: CInt, request: CUnsignedLong, args: Any*): CInt = extern

}
