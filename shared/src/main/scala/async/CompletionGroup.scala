package gears.async
import scala.collection.mutable
import scala.util.Success

import Future.Promise

/** A group of cancellable objects that are completed together. Cancelling the group means cancelling all its
  * uncompleted members.
  */
class CompletionGroup extends Cancellable.Tracking:
  private val members: mutable.Set[Cancellable] = mutable.Set()
  private var canceled: Boolean = false
  private var cancelWait: Option[Promise[Unit]] = None

  /** Cancel all members */
  def cancel(): Unit =
    synchronized:
      if canceled then Seq.empty
      else
        canceled = true
        members.toSeq
    .foreach(_.cancel())

  /** Wait for all members of the group to complete and unlink themselves. */
  private[async] def waitCompletion()(using Async): Unit =
    synchronized:
      if members.nonEmpty && cancelWait.isEmpty then cancelWait = Some(Promise())
    cancelWait.foreach(cWait => cWait.await)
    unlink()

  /** Add given member to the members set. If the group has already been cancelled, cancels that member immediately. */
  def add(member: Cancellable): Unit =
    if register(member) then member.cancel()

  /** Adds `member` to the current group. Note that the caller has to manually cancel the member if this function
    * returns `true`.
    * @return
    *   Whether the group has already been cancelled.
    */
  private[async] def register(member: Cancellable): Boolean = synchronized:
    members += member // Add this member no matter what since we'll wait for it still
    canceled

  /** Remove given member from the members set if it is an element */
  def drop(member: Cancellable): Unit =
    // Whoever waits for the group to be empty is told with the monitor let go: telling them runs their listeners.
    val emptied = synchronized:
      members -= member
      if members.isEmpty then cancelWait else None
    emptied.foreach(_.complete(Success(())))

  def isCancelled = canceled

object CompletionGroup:
  /** A sentinel group of cancellables that are in fact not linked to any real group. `cancel`, `add`, and `drop` do
    * nothing when called on this group.
    */
  object Unlinked extends CompletionGroup:
    override def cancel(): Unit = ()
    override def waitCompletion()(using Async): Unit = ()
    override def add(member: Cancellable): Unit = ()
    override private[async] def register(member: Cancellable): Boolean = false
    override def drop(member: Cancellable): Unit = ()
  end Unlinked

end CompletionGroup
