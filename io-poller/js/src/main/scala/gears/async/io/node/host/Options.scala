package gears.async.io
package node
package host

/** Socket option support and validation for the Node.js backend:
  *
  *   - `NoDelay`: supported on TCP connections via `socket.setNoDelay` (tracked in Scala since Node has no getter).
  *   - `ReceiveBuffer` / `SendBuffer`: supported on datagram sockets only (`setRecvBufferSize` / `setSendBufferSize`,
  *     not exposed by Node for stream sockets).
  *   - `KeepAlive`: unsupported (`socket.setKeepAlive` only sets initial delay, not probe interval or count).
  *   - `DontFragment`: unsupported (no Node API).
  *   - `ReusePort`: unsupported (`reusePort` is only supported on some OSes, not macOS, with no pre-bind probe).
  */
private[node] object Options {
  import SocketOption.*

  def supports(option: SocketOption[?], kind: Kind): Boolean =
    option.appliesTo(kind) && (option match {
      case NoDelay                    => true
      case ReceiveBuffer | SendBuffer => kind == Kind.BoundDatagram || kind == Kind.ConnectedDatagram
      case _                          => false
    })

  /** Returns whether `option` can be read and modified on an open socket of `kind`. */
  def onOpen(option: SocketOption[?], kind: Kind): Boolean =
    SocketOption.onSocket(option, kind) && supports(option, kind)

  def canChange(option: SocketOption[?], kind: Kind): Boolean = option != ReusePort && onOpen(option, kind)

  /** Validates `options` for opening a socket of `kind`, throwing `IllegalArgumentException` if unsupported. */
  def check(options: SocketOptions, kind: Kind): Unit =
    for option <- options.options do {
      if !option.appliesTo(kind) then
        throw new IllegalArgumentException(s"$option does not apply to a ${kind.description}")
      if !supports(option, kind) then
        throw new IllegalArgumentException(s"This backend has no socket option $option for a ${kind.description}")
    }
}
