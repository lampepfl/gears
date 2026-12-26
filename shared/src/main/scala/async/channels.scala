package gears.async
import gears.async.Async.Source
import gears.async.Listener.acceptingListener
import gears.async.listeners.lockBoth

import java.util.concurrent.locks.ReentrantLock
import scala.collection.mutable
import scala.util.control.Breaks.{break, breakable}
import scala.util.{Failure, Success, Try}

import Channel.{Closed, Res}
import mutable.{ArrayBuffer, ListBuffer}

/** The part of a channel one can send values to. Blocking behavior depends on the implementation.
  */
trait SendableChannel[-T]:
  /** Create an [[Async.Source]] representing the send action of value `x`.
    *
    * Note that *each* listener attached to and accepting an [[Unit]] value corresponds to `x` being sent once.
    *
    * To create an [[Async.Source]] that sends the item exactly once regardless of listeners attached, wrap the [[send]]
    * operation inside a [[gears.async.Future]]:
    * {{{
    * val sendOnce = Future(ch.send(x))
    * }}}
    *
    * @return
    *   an [[Async.Source]] that resolves with `Right(())` when `x` is sent to the channel, `Left(Closed)` if the
    *   channel is already closed, `Left(Failed(cause))` if it was closed by a failure, or `Left(Cancelled)` if it was
    *   cancelled. This source will perform a send operation every time a listener is attached to it, or every time it
    *   is [[Async$.await]]ed on.
    */
  def sendSource(x: T): Async.Source[Res[Unit]]

  /** Send `x` over the channel, suspending until the item has been sent or, if the channel is buffered, queued.
    * @throws ChannelClosedException
    *   if the channel was closed, a [[ChannelCancelledException]] if it was cancelled.
    */
  def send(x: T)(using Async): Unit = sendSource(x).awaitResult match
    case Right(_)  => ()
    case Left(end) => throw Channel.exception(end)
end SendableChannel

/** The part of a channel one can read values from. Blocking behavior depends on the implementation.
  */
trait ReadableChannel[+T]:
  /** An [[Async.Source]] corresponding to items being sent over the channel. Note that *each* listener attached to and
    * accepting a [[Right]] value corresponds to one value received over the channel. It resolves with `Left(Closed)`
    * once the channel is closed and every item sent before that has been received, with `Left(Failed(cause))` instead
    * if it was closed by a failure, or with `Left(Cancelled)` if the channel was [[cancel cancelled]] before that.
    *
    * To create an [[Async.Source]] that reads *exactly one* item regardless of listeners attached, wrap the [[read]]
    * operation inside a [[gears.async.Future]].
    * {{{
    * val readOnce = Future(ch.read(x))
    * }}}
    */
  val readSource: Async.Source[Res[T]]

  /** Read an item from the channel, suspending until the item has been received. Returns `Left(Closed)` if the channel
    * was closed and every item sent before that has been received, `Left(Failed(cause))` if it was closed by a failure
    * instead, or `Left(Cancelled)` if it was [[cancel cancelled]] first.
    */
  def read()(using Async): Res[T] = readSource.awaitResult

  /** Abandons the channel: nothing more will be read from it. Items that it still holds are dropped. Sends from now on,
    * and those still waiting, fail with [[ChannelCancelledException]], and readers get `Left(Cancelled)`.
    *
    * This also ends what is left to read of a channel that was closed before. One that was closed and has been read to
    * its end has lost nothing: cancelling it has no effect, and its readers still get `Left(Closed)`, or
    * `Left(Failed(cause))`.
    *
    * If the items must be released, close the channel and read those that are left instead.
    */
  def cancel(): Unit
end ReadableChannel

/** A generic channel that can be sent to, received from and closed.
  *
  * Closing a channel ends the sending side only: no more sends can begin, but every item whose send had begun can still
  * be received, after which readers are told that the channel is closed. A sender can therefore close the channel to
  * signal the end of its items. The receiving side is ended by [[ReadableChannel.cancel cancel]], for a reader that
  * wants no more: it drops what the channel holds, and fails the senders.
  * @example
  *   {{{
  * // send from one Future, read from multiple
  * val ch = SyncChannel[Int]()
  * val sender = Future:
  *   for i <- 1 to 20 do
  *     ch.send(i)
  *   ch.close()
  * val receivers = (1 to 5).map: n =>
  *   Future:
  *     boundary:
  *       while true:
  *         ch.read() match
  *           case Right(k) => println(s"Receiver $n got: $k")
  *           case Left(_) => boundary.break()
  *
  * receivers.awaitAll
  *   }}}
  * @see
  *   [[SyncChannel]], [[BufferedChannel]] and [[UnboundedChannel]] for channel implementations.
  */
trait Channel[T] extends SendableChannel[T], ReadableChannel[T], java.io.Closeable:
  /** Restrict this channel to send-only. */
  inline final def asSendable: SendableChannel[T] = this

  /** Restrict this channel to read-only. */
  inline final def asReadable: ReadableChannel[T] = this

  /** Closes the channel for sending. Sends from now on fail with [[ChannelClosedException]]. Items that the channel
    * already holds can still be read, and so can those of sends still waiting for a reader or for room in the buffer,
    * which finish as they would have before the close. Readers get `Left(Closed)` after the last item, and those
    * waiting now get it at once. Closing again has no effect.
    *
    * If nothing reads the channel any more, waiting sends are not ended by this, but by [[cancel]].
    */
  def close(): Unit

  /** Closes the channel for sending, as [[close]] does, because of a failure: whoever sends to it cannot go on, and
    * what was sent is not all there was to be. Readers get `Left(Failed(cause))` after the last item, in place of
    * `Left(Closed)`, and sends from now on fail with a [[ChannelClosedException]] that has this cause. If the channel
    * is closed already, this has no effect.
    *
    * An item that could not be made, where others follow, is better sent as one: in a channel of `Try`s, for example.
    */
  def fail(cause: Throwable): Unit

  /** Restrict this channel to close-only. */
  inline final def asCloseable: java.io.Closeable = this

  protected type Reader = Listener[Res[T]]
  protected type Sender = Listener[Res[Unit]]
end Channel

/** Synchronous channels, sometimes called rendez-vous channels, has the following semantics:
  *   - [[Channel.send send]] to an unclosed channel blocks until a [[Channel.read read]] listener commits to receiving
  *     the value (via successfully locking).
  *
  * See [[SyncChannel$.apply]] for creation of synchronous channels.
  */
trait SyncChannel[T] extends Channel[T]

/** Buffered channels are channels with an internal value buffer (represented internally as an array with positive
  * size). They have the following semantics:
  *   - [[Channel.send send]], when the buffer is not full, appends the value to the buffer and success immediately.
  *   - [[Channel.send send]], when the buffer is full, suspends until some buffer slot is freed and assigned to this
  *     sender.
  *
  * See [[BufferedChannel$.apply]] for creation of buffered channels.
  */
trait BufferedChannel[T] extends Channel[T]

/** Unbounded channels are buffered channels that do not have an upper bound on the number of items in the channel. In
  * other words, the buffer is treated as never being full and will expand as needed.
  *
  * See [[UnboundedChannel$.apply]] for creation of unbounded channels.
  */
trait UnboundedChannel[T] extends BufferedChannel[T]:
  /** Sends the item immediately.
    *
    * @throws ChannelClosedException
    *   if the channel is closed.
    */
  def sendImmediately(x: T): Unit

/** The exception raised by [[Channel.send send]] (or [[UnboundedChannel.sendImmediately]]) on a closed [[Channel]].
  *
  * [[ChannelMultiplexer]] also sends it, as `Failure(ChannelClosedException)`, to all subscribers when it is closed.
  */
class ChannelClosedException(cause: Throwable | Null) extends Exception(cause):
  def this() = this(null)

/** The [[ChannelClosedException]] of a send on a channel that was [[ReadableChannel.cancel cancelled]]: nobody will
  * read the item.
  */
class ChannelCancelledException extends ChannelClosedException

object SyncChannel:
  /** Creates a new [[SyncChannel]]. */
  def apply[T](): SyncChannel[T] = Impl()

  private class Impl[T] extends Channel.Impl[T] with SyncChannel[T]:
    override def pollRead(r: Reader): Boolean = locked:
      // match reader with buffer of senders, which may still wait after the channel is closed
      cells.matchReader(r) || checkClosed(readSource, r)

    override def pollSend(src: CanSend, s: Sender): Boolean = locked:
      // match reader with buffer of senders
      checkClosed(src, s) || cells.matchSender(src, s)
  end Impl
end SyncChannel

object BufferedChannel:
  /** Create a new buffered channel with the given buffer size. */
  def apply[T](size: Int = 10): BufferedChannel[T] = Impl(size)

  private class Impl[T](size: Int) extends Channel.Impl[T] with BufferedChannel[T]:
    require(size > 0, "Buffered channels must have a buffer size greater than 0")
    val buf = new mutable.Queue[T](size)

    override protected def holdsItems: Boolean = !buf.isEmpty
    override protected def dropItems(): Unit = buf.clear()

    // Match a reader -> check space in buf -> fail
    override def pollSend(src: CanSend, s: Sender): Boolean = locked:
      checkClosed(src, s) || cells.matchSender(src, s) || senderToBuf(src, s)

    // Check space in buf -> fail
    // If we can pop from buf -> try to feed a sender
    override def pollRead(r: Reader): Boolean = locked:
      if !buf.isEmpty then
        if r.completeNow(Right(buf.head), readSource) then
          buf.dequeue()
          // A cancelled sender may still be queued when its drop request could not acquire the channel lock.
          while cells.hasSender && buf.size < size do
            val (src, s) = cells.nextSender
            cells.dequeue() // buf always has space available after dequeue
            senderToBuf(src, s)
        true
      else checkClosed(readSource, r) // only once everything sent before the close has been read

    // Try to add a sender to the buffer
    def senderToBuf(src: CanSend, s: Sender): Boolean =
      if buf.size < size then
        if s.completeNow(Right(()), src) then buf += src.item
        true
      else false
  end Impl
end BufferedChannel

object UnboundedChannel:
  /** Creates a new [[UnboundedChannel]]. */
  def apply[T](): UnboundedChannel[T] = Impl[T]()

  private final class Impl[T]() extends Channel.Impl[T] with UnboundedChannel[T] {
    val buf = new mutable.Queue[T]()

    override protected def holdsItems: Boolean = !buf.isEmpty
    override protected def dropItems(): Unit = buf.clear()

    override def sendImmediately(x: T): Unit =
      var result: SendResult = Left(Closed)
      pollSend(CanSend(x), acceptingListener((r, _) => result = r))
      result.left.foreach(end => throw Channel.exception(end))

    override def pollRead(r: Reader): Boolean = locked:
      if !buf.isEmpty then
        if r.completeNow(Right(buf.head), readSource) then
          // there are never senders in the cells
          buf.dequeue()
        true
      else checkClosed(readSource, r) // only once everything sent before the close has been read

    override def pollSend(src: CanSend, s: Sender): Boolean = locked:
      if checkClosed(src, s) || cells.matchSender(src, s) then true
      else if s.completeNow(Right(()), src) then
        buf += src.item
        true
      else false
  }
end UnboundedChannel

object Channel:
  /** Why a channel gives or takes nothing more: it was [[Closed$ closed]], it [[Failed failed]], or it was
    * [[Cancelled$ cancelled]].
    */
  sealed trait Closed

  /** Signals that the channel is closed. To a reader, also that nothing was lost: every item sent has been read. */
  case object Closed extends Closed

  /** Signals that the channel was closed by [[Channel.fail]]. To a reader, that every item sent has been read, but that
    * the sending side could not send all it had to.
    */
  final case class Failed(cause: Throwable) extends Closed

  /** Signals that the channel was [[ReadableChannel.cancel cancelled]] before everything was read. To a reader, that
    * items may be missing after the last one read; to a sender, that nobody will read what it sends.
    */
  case object Cancelled extends Closed

  private[async] type Res[T] = Either[Closed, T]

  private[async] def exception(end: Closed): ChannelClosedException = end match
    case Closed        => ChannelClosedException()
    case Failed(cause) => ChannelClosedException(cause)
    case Cancelled     => ChannelCancelledException()

  private[async] abstract class Impl[T] extends Channel[T]:
    protected type ReadResult = Res[T]
    protected type SendResult = Res[Unit]

    // How the channel has ended, or null while it is open. Guarded by the lock.
    private var ended: Closed | Null = null
    val cells = CellBuf()

    // The channel's lock, which its sources hold to match senders with readers, and to queue and drop them.
    private val lock = ReentrantLock()

    /** Runs `body` holding the channel's lock, which is reentrant. */
    protected final inline def locked[A](inline body: A): A =
      lock.lock()
      try body
      finally lock.unlock()

    /** Listener removal is optional: dead listeners reject completion and are skipped when matching or refilling. Never
      * wait for this lock during cleanup, since the caller may hold another source's or listener's lock. Also skip
      * reentrant cleanup: a listener's acquire or complete can call back here while cells is being traversed.
      */
    private inline def tryDrop(inline body: Unit): Unit =
      if !lock.isHeldByCurrentThread && lock.tryLock() then
        try body
        finally lock.unlock()

    private def dropReader(r: Reader): Unit =
      tryDrop { cells.dropReader(r) }

    private def dropSender(src: CanSend, s: Sender): Unit =
      tryDrop { cells.dropSender(src, s) }

    // Poll a reader, returning false if it should be put into queue
    def pollRead(r: Reader): Boolean
    // Poll a reader, returning false if it should be put into queue
    def pollSend(src: CanSend, s: Sender): Boolean

    protected final def checkClosed[T](src: Async.Source[Res[T]], l: Listener[Res[T]]): Boolean =
      val end = ended
      if end != null then
        l.completeNow(Left(end), src)
        true
      else false

    override val readSource: Source[ReadResult] = new Source {
      override def poll(k: Reader): Boolean = pollRead(k)
      override def onComplete(k: Reader): Unit = locked:
        if !pollRead(k) then cells.addReader(k)
      override def dropListener(k: Reader): Unit = dropReader(k)
    }
    override final def sendSource(x: T): Source[SendResult] = CanSend(x)
    override final def close(): Unit = endSending(Closed)
    override final def fail(cause: Throwable): Unit = endSending(Failed(cause))

    private def endSending(end: Closed): Unit =
      locked:
        if ended == null then
          ended = end
          // Senders that wait began before the close: a reader still takes what they send.
          if cells.hasReader then cells.cancel(end)
    override final def cancel(): Unit =
      locked:
        // A channel that was closed and has been read to its end has lost nothing, and stays as it is.
        if ended == null || holdsItems || cells.hasSender then
          ended = Cancelled
          dropItems()
          cells.cancel(Cancelled)

    /** Whether there are items in the channel's buffer, if it has one. Called holding the channel's lock. */
    protected def holdsItems: Boolean = false

    /** Drops the items in the channel's buffer, if it has one. Called holding the channel's lock. */
    protected def dropItems(): Unit = ()

    /** Complete a pair of locked sender and reader. */
    protected final def complete(src: CanSend, reader: Listener[ReadResult], sender: Listener[SendResult]) =
      reader.complete(Right(src.item), readSource)
      sender.complete(Right(()), src)

    // Not a case class because equality should be referential, as otherwise
    // dependent on a (possibly odd) equality of T. Users do not expect that
    // cancelling a send of a given item might in fact cancel that of an equal one.
    protected final class CanSend(val item: T) extends Source[SendResult] {
      override def poll(k: Listener[SendResult]): Boolean = pollSend(this, k)
      override def onComplete(k: Listener[SendResult]): Unit = locked:
        if !pollSend(this, k) then cells.addSender(this, k)
      override def dropListener(k: Listener[SendResult]): Unit = dropSender(this, k)
    }

    /** CellBuf is a queue of cells, which consists of a sleeping sender or reader. The queue always guarantees that
      * there are *only* all readers or all senders. It must be used holding the channel's lock.
      */
    private[async] class CellBuf():
      type Cell = Reader | (CanSend, Sender)
      // reader == 0 || sender == 0 always
      private var reader = 0
      private var sender = 0

      private val pending = mutable.Queue[Cell]()

      /* Boring push/pop methods */

      def hasReader = reader > 0
      def hasSender = sender > 0
      def nextReader =
        require(reader > 0)
        pending.head.asInstanceOf[Reader]
      def nextSender =
        require(sender > 0)
        pending.head.asInstanceOf[(CanSend, Sender)]
      def dequeue() =
        pending.dequeue()
        if reader > 0 then reader -= 1 else sender -= 1
      def addReader(r: Reader): this.type =
        require(sender == 0)
        reader += 1
        pending.enqueue(r)
        this
      def addSender(src: CanSend, s: Sender): this.type =
        require(reader == 0)
        sender += 1
        pending.enqueue((src, s))
        this
      def dropReader(r: Reader): this.type =
        if reader > 0 then if pending.removeFirst(_ == r).isDefined then reader -= 1
        this
      def dropSender(src: CanSend, s: Sender): this.type =
        if sender > 0 then if pending.removeFirst(_ == (src, s)).isDefined then sender -= 1
        this

      /** Match a possible reader to a queue of senders: try to go through the queue with lock pairing, stopping when
        * finding a good pair.
        */
      def matchReader(r: Reader): Boolean =
        while hasSender do
          val (src, s) = nextSender
          tryComplete(src, s)(r) match
            case ()                        => return true
            case listener if listener == r => return true
            case _                         => dequeue() // drop gone sender from queue
        false

      /** Match a possible sender to a queue of readers: try to go through the queue with lock pairing, stopping when
        * finding a good pair.
        */
      def matchSender(src: CanSend, s: Sender): Boolean =
        while hasReader do
          val r = nextReader
          tryComplete(src, s)(r) match
            case ()                        => return true
            case listener if listener == s => return true
            case _                         => dequeue() // drop gone reader from queue
        false

      private inline def tryComplete(src: CanSend, s: Sender)(r: Reader): s.type | r.type | Unit =
        lockBoth(r, s) match
          case true =>
            Impl.this.complete(src, r, s)
            dequeue() // drop completed reader/sender from queue
            ()
          case listener: (r.type | s.type) => listener

      /** Tells every waiting reader or sender how the channel has ended. */
      def cancel(end: Closed) =
        // Emptied first: a listener may use the channel again as it completes.
        val waiting = pending.removeAll()
        reader = 0
        sender = 0
        waiting.foreach {
          case (src, s)  => s.completeNow(Left(end), src)
          case r: Reader => r.completeNow(Left(end), readSource)
        }
    end CellBuf
  end Impl
end Channel

/** Channel multiplexer is an object where one can register publisher and subscriber channels. When it is run, it
  * continuously races the set of publishers and once it reads a value, it sends a copy to each subscriber.
  *
  * A subscriber channel that is closed is removed from the multiplexer's set, and so is a publisher channel, once every
  * item it still held has been read.
  *
  * For an unchanging set of publishers and subscribers and assuming that the multiplexer is the only reader of the
  * publisher channels, every subscriber will receive the same set of messages, in the same order and it will be exactly
  * all messages sent by the publishers. The only guarantee on the order of the values the subscribers see is that
  * values from the same publisher will arrive in order.
  *
  * Channel multiplexer can also be closed, in that case all subscribers will receive `Failure(ChannelClosedException)`
  * but no attempt at closing either publishers or subscribers will be made.
  */
trait ChannelMultiplexer[T] extends java.io.Closeable:
  /** Run the multiplexer. Returns after this multiplexer has been cancelled. */
  def run()(using Async): Unit

  def addPublisher(c: ReadableChannel[T]): Unit
  def removePublisher(c: ReadableChannel[T]): Unit

  def addSubscriber(c: SendableChannel[Try[T]]): Unit
  def removeSubscriber(c: SendableChannel[Try[T]]): Unit
end ChannelMultiplexer

object ChannelMultiplexer:
  private enum Message:
    case Quit, Refresh

  def apply[T](): ChannelMultiplexer[T] = Impl[T]()

  private class Impl[T] extends ChannelMultiplexer[T]:
    private var isClosed = false
    private val publishers = ArrayBuffer[ReadableChannel[T]]()
    private val subscribers = ArrayBuffer[SendableChannel[Try[T]]]()
    private val infoChannel = UnboundedChannel[Message]()

    def run()(using Async) = {
      var shouldTerminate = false
      while (!shouldTerminate) {
        val publishersCopy = synchronized(publishers.toSeq)

        Async.select(
          (infoChannel.readSource ~~> {
            case Left(_) | Right(Message.Quit) =>
              val subscribersCopy = synchronized(subscribers.toList)
              for (s <- subscribersCopy) s.send(Failure(ChannelClosedException()))
              shouldTerminate = true
            case Right(Message.Refresh) => ()
          }) +:
            publishersCopy.map { pub =>
              pub.readSource ~~> {
                case Right(v) =>
                  val subscribersCopy = synchronized(subscribers.toList)
                  var c = 0
                  for (s <- subscribersCopy) {
                    c += 1
                    try s.send(Success(v))
                    catch
                      case closedEx: ChannelClosedException =>
                        removeSubscriber(s)
                  }
                case Left(_) => removePublisher(pub)
              }
            }*
        )
      }
    }

    override def close(): Unit =
      val shouldStop = synchronized:
        if !isClosed then
          isClosed = true
          true
        else false
      if shouldStop then infoChannel.sendImmediately(Message.Quit)

    override def removePublisher(c: ReadableChannel[T]): Unit =
      synchronized:
        if isClosed then throw ChannelClosedException()
        publishers -= c
      infoChannel.sendImmediately(Message.Refresh)

    override def removeSubscriber(c: SendableChannel[Try[T]]): Unit = synchronized:
      if isClosed then throw ChannelClosedException()
      subscribers -= c

    override def addPublisher(c: ReadableChannel[T]): Unit =
      synchronized:
        if isClosed then throw ChannelClosedException()
        publishers += c
      infoChannel.sendImmediately(Message.Refresh)

    override def addSubscriber(c: SendableChannel[Try[T]]): Unit = synchronized:
      if isClosed then throw ChannelClosedException()
      subscribers += c

end ChannelMultiplexer
