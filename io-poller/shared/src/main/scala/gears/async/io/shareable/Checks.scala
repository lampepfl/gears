package gears.async.io
package shareable

import java.nio.ByteBuffer

/** Shared validation checks and exception constructors used by all backends when building operations. */
private[io] object Checks {

  /** Validates `options` when building an opener for a socket of `kind`, ensuring each option applies to `kind` and is
    * accepted by `supports`. Throws `IllegalArgumentException` otherwise.
    */
  def checkOptions(
      options: SocketOptions,
      supports: (SocketOption[?], SocketOption.Kind) => Boolean,
      kind: SocketOption.Kind
  ): Unit =
    for option <- options.options do {
      if !option.appliesTo(kind) then throw notFor(option, kind)
      if !supports(option, kind) then throw noOption(option, kind)
    }

  /** Returns the exception for a socket `option` that applies to `kind` but is not supported by this backend. */
  def noOption(option: SocketOption[?], kind: SocketOption.Kind): IllegalArgumentException =
    new IllegalArgumentException(s"This backend has no socket option $option for a ${kind.description} here")

  /** Returns the exception for a socket `option` that does not apply to sockets of `kind`. */
  def notFor(option: SocketOption[?], kind: SocketOption.Kind): IllegalArgumentException =
    new IllegalArgumentException(s"$option does not apply to a ${kind.description}")

  /** Validates a filesystem path, rejecting NUL bytes that would truncate C strings and target a different path. */
  def checkPath(path: String): Unit =
    if path.indexOf('\u0000') >= 0 then
      throw new IllegalArgumentException(s"The path has a NUL in it: ${path.replace("\u0000", "\\0")}")

  /** Validates a host name for resolution, rejecting empty strings (which the JDK would treat as loopback) and NUL
    * bytes.
    */
  def checkHost(host: String): Unit = {
    if host.isEmpty then throw new IllegalArgumentException("An empty host name names no host")
    if host.indexOf('\u0000') >= 0 then
      throw new IllegalArgumentException(s"The host name has a NUL in it: ${host.replace("\u0000", "\\0")}")
  }

  /** Validates a Unix socket path when building an operation, rejecting empty paths (unnamed sockets omit the path) and
    * NUL bytes.
    */
  def unix(address: UnixAddress): UnixAddress = {
    if address.path.isEmpty then throw new IllegalArgumentException("An empty Unix socket path names no file")
    checkPath(address.path)
    address
  }

  /** Validates that a file offset is non-negative. */
  def checkOffset(offset: Long): Unit =
    if offset < 0 then throw new IllegalArgumentException(s"A file offset must not be negative: $offset")

  /** Returns `addresses` resolved for `host`, throwing `IOException` if empty (no IPv4 or IPv6 address). */
  def resolved(host: String, addresses: List[IpAddress]): List[IpAddress] =
    if addresses.isEmpty then throw new java.io.IOException(s"Failed to resolve $host: it has no IPv4 or IPv6 address")
    else addresses

  /** Checks that all `slots` are empty before submitting an operation, returning an `IllegalArgumentException` if any
    * still holds a value (otherwise an opened/accepted handle or received value would have nowhere to go and could
    * leak), or `null` if all are empty.
    */
  def notEmpty(slots: Slot[?]*): IllegalArgumentException | Null =
    if slots.forall(_.isEmpty) then null
    else
      new IllegalArgumentException("The op's slot still holds a value, not yet cleared, which the op would overwrite")

  /** Throws `IllegalArgumentException` if `slot` still holds a value (see `notEmpty`). */
  def checkEmpty(slot: Slot[?]): Unit =
    if !slot.isEmpty then throw notEmpty(slot).nn

  /** Validates that a vectored operation is given at least one buffer. */
  def checkBuffers(bufs: Array[ByteBuffer]): Unit =
    if bufs.isEmpty then throw new IllegalArgumentException("A vectored op takes at least one buffer")

  /** Returns whether any buffer in `bufs` has remaining space or bytes. */
  def anyRemaining(bufs: Array[ByteBuffer]): Boolean = bufs.exists(_.hasRemaining())

  /** Returns the total number of remaining bytes across `bufs`. */
  def remaining(bufs: Array[ByteBuffer]): Long = bufs.foldLeft(0L)(_ + _.remaining())

  /** Returns the exception for a vectored read when none of `bufs` has remaining capacity (see `bufferFull`). */
  def buffersFull(bufs: Array[ByteBuffer]): IllegalArgumentException =
    new IllegalArgumentException(s"No buffer has room, so a read into them can read nothing: ${bufs.mkString(", ")}")

  /** Returns the exception for a read into a full `buf`: reading zero bytes would be indistinguishable from EOF, so the
    * operation fails before reading or waiting.
    */
  def bufferFull(buf: ByteBuffer): IllegalArgumentException =
    new IllegalArgumentException(s"The buffer is full, so a read into it can read nothing: $buf")

  /** Returns the exception for a datagram receive into a zero-capacity `buf`, which would drop the entire packet. */
  def noCapacity(buf: ByteBuffer): IllegalArgumentException =
    new IllegalArgumentException(s"The buffer has no capacity, so a packet received into it would be dropped: $buf")

  /** Returns the exception for sending an empty packet on a connected datagram socket, which not all backends support
    * (see `IpDatagrams.send`).
    */
  def emptyPacket(buf: ByteBuffer): IllegalArgumentException =
    new IllegalArgumentException(s"The buffer is empty, and an empty packet is not sent on a connected socket: $buf")

  /** Validates that `buf` is writable (not read-only) when building a read operation, throwing
    * `IllegalArgumentException` otherwise. All other writable buffers (direct or heap) are accepted.
    */
  def checkFillable(buf: ByteBuffer): Unit =
    if buf.isReadOnly() then throw new IllegalArgumentException(s"A read-only buffer cannot be read into: $buf")

  /** Applies `checkFillable` to each buffer in `bufs`. */
  def checkFillable(bufs: Array[ByteBuffer]): Unit = bufs.foreach(checkFillable)
}
