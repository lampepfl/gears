package gears.async.io
package shareable

/** Single-use immediate operation that opens a handle (such as a listener, datagram socket, or FIFO) via `open` and
  * stores it in `into`.
  */
abstract class AbstractOpenOp[K <: BaseHandle](into: Slot[K]) extends ImmediateOp {

  /** Creates a handle owned by `owner`, or throws on failure (must not leak descriptors if it throws). The caller
    * invokes `BaseHandle.open` on the returned handle once fully constructed.
    */
  protected def open(owner: HandleOwner): K

  /** Validates that `into` is empty before opening the handle so it cannot leak. */
  override def onEntry(): Unit =
    super.onEntry()
    Checks.checkEmpty(into)

  final def perform(owner: HandleOwner): Unit =
    val made = open(owner)
    made.open()
    into.set(made)
}

/** Single-use immediate operation that executes one non-blocking call on an open handle (e.g., write-side shutdown)
  * while holding a work claim so closed handles reject it and close waits for it.
  */
abstract class AbstractHandleCallOp[H <: BaseHandle](handle: H) extends ImmediateOp {

  /** Executes the non-blocking call on `handle` while a work claim is held. */
  protected def call(handle: H): Unit

  final def perform(owner: HandleOwner): Unit =
    owner.check(handle)
    handle.claimWork()
    try call(handle)
    finally handle.releaseWork()
}

/** Single-use operation that connects a stream socket: opens the socket and initiates a non-blocking connect, then
  * waits for write readiness until the connection finishes. Stores the handle in `into` on success; if it fails, is
  * cancelled, or times out before completing, leaves `into` empty and closes the socket so it does not leak.
  */
abstract class AbstractConnectOp[H <: ReadinessHandle](into: Slot[H])
    extends SingleUseAbstractTimerHeapOp,
      ReadyWaiting {

  /** Connected socket type constrained to be monitored by this operation's `Source`. */
  type Connecting = H { type Source = AbstractConnectOp.this.Source }

  /** Creates a socket owned by `owner` and initiates a non-blocking connect, or throws on failure. The caller invokes
    * `open()` on the returned handle.
    */
  protected def startConnect(owner: HandleOwner): Connecting

  /** Returns `true` if `socket`'s connection completed, `false` if still in progress, or throws on failure. Must not
    * block.
    */
  protected def finishConnect(socket: H): Boolean

  private var socket: H | Null = null

  /** Whether the connected handle was stored in `into`. Written before settling the operation and read by the performer
    * afterward to decide whether to close an unpublished socket.
    */
  private var published = false

  protected final def isRead: Boolean = false

  override def onEntry(): Unit =
    super.onEntry()
    Checks.checkEmpty(into)

  protected final def attempt(): Moved =
    val connecting = socket.nn
    if !finishConnect(connecting) then Moved.Blocked
    else
      into.set(connecting)
      published = true
      Moved(0)

  final def performConnect(self: Source)(using gears.async.Async): Unit =
    val opened = startConnect(self.handleOwner)
    opened.open()
    socket = opened
    try performWhenReadyOn(opened)(self)
    finally
      if !published then
        // Nothing else has the socket, so this closes it here and now; a failure to is not the op's.
        try opened.requestClose(): Unit
        catch case _: java.io.IOException => ()
}

/** Accepts one pending connection from `listener`, waiting if none is queued. Concurrent accepts on the same listener
  * take turns in FIFO order (see `WaiterQueue`).
  */
abstract class AbstractAcceptOp[L <: ReadinessHandle, C <: BaseHandle](
    listener: L,
    into: Slot[C]
) extends AbstractReadinessOp[L](listener) {

  /** Non-blocking accept of one pending connection on `listener` (owned by the listener's run), or `null` if none is
    * pending. The caller invokes `open()` on the returned handle.
    */
  protected def accept(listener: L): C | Null

  protected final def isRead: Boolean = true

  override def onEntry(): Unit =
    super.onEntry()
    Checks.checkEmpty(into)

  protected final def attempt(): Moved =
    val accepted = accept(listener)
    if accepted == null then Moved.Blocked
    else
      accepted.nn.open()
      into.set(accepted.nn)
      Moved(1)
}

/** Accepts at least one and up to `max` pending connections from `listener`, waiting if none is queued. */
abstract class AbstractAcceptAllOp[
    L <: ReadinessHandle,
    C <: BaseHandle: scala.reflect.ClassTag
](
    listener: L,
    into: Slot[Array[C]],
    max: Int
) extends AbstractReadinessOp[L](listener) {
  if max <= 0 then throw new IllegalArgumentException(s"max must be positive, not $max")

  /** Same contract as `AbstractAcceptOp.accept`. */
  protected def accept(listener: L): C | Null

  protected final def isRead: Boolean = true

  override def onEntry(): Unit =
    super.onEntry()
    Checks.checkEmpty(into)

  protected final def attempt(): Moved =
    val first = accept(listener)
    if first == null then Moved.Blocked
    else
      first.nn.open()
      val accepted = scala.collection.mutable.ArrayBuffer[C](first.nn)
      // What is accepted is the caller's whatever happens to the next: one that fails ends the batch, not the op.
      var more = true
      while more && accepted.size < max do
        val next =
          try accept(listener)
          catch case _: java.io.IOException => null
        if next == null then more = false
        else
          next.nn.open()
          accepted += next.nn
      into.set(accepted.toArray)
      Moved(accepted.size)
}
