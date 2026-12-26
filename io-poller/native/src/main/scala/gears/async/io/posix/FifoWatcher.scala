package gears.async.io
package posix

import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.immutable
import scala.collection.mutable
import scala.scalanative.libc.errno
import scala.scalanative.posix.errno.EBADF
import scala.scalanative.posix.errno.EINTR
import scala.scalanative.posix.fcntl
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** Background `select`-based watcher (lazily started on first use) for descriptors whose EOF `kqueue` does not report.
  * On macOS, neither `kqueue` nor `poll` signals EOF when a FIFO's writer closes, whereas `select` reports it readable
  * (matching libuv's `uv__stream_try_select` workaround).
  *
  * Watches are one-shot per owner (replacing any previous watch for that owner) and invoke `onReadable` only on EOF
  * (when `select` sees readiness with no bytes available; actual data readiness is left to kqueue). Call `forget`
  * before closing a descriptor so a reused fd is not watched spuriously.
  */
private[io] object FifoWatcher extends FifoWatcher(FifoSelect.gears_select_readable(_, _, _))

/** @param select
  *   waits until one of `count` descriptors is readable and reports which are, like `gears_select_readable`
  */
private[io] class FifoWatcher(select: (Ptr[CInt], CInt, Ptr[CInt]) => CInt) {

  // Guarded by `lock`: the watches, by descriptor and then by owner, and the thread's wake-up pipe once started.
  private val lock = new Object
  private val watches = mutable.HashMap.empty[Int, Watched]

  /** The watches of one descriptor. Adding a watch makes a new `Watched`, so that a `select` result can be told apart
    * from watches added since, whether for the same descriptor or for a new one with the same number.
    */
  private final class Watched(val owners: immutable.Map[AnyRef, () => Unit])

  private var wakeRead = -1
  private var wakeWrite = -1
  private val started = new AtomicBoolean(false)

  /** Registers a one-shot `select` watch on `fd` for `owner` (replacing any prior watch for `owner`), invoking
    * `onReadable` on the watcher thread when EOF is detected. `onReadable` must not block.
    */
  def watch(fd: Int, owner: AnyRef, onReadable: () => Unit): Unit = {
    if !started.get() then start()
    lock.synchronized {
      val others = watches.get(fd).fold(immutable.Map.empty[AnyRef, () => Unit])(_.owners)
      watches.update(fd, new Watched(others.updated(owner, onReadable)))
      poke()
    }
  }

  /** Removes any active watch on `fd` before it is closed (no-op if the watcher thread was never started). */
  def forget(fd: Int): Unit =
    if started.get() then
      lock.synchronized {
        if watches.remove(fd).isDefined then poke()
      }

  private def start(): Unit = lock.synchronized {
    if !started.get() then {
      val ends = stackalloc[CInt](2)
      if unistd.pipe(ends) != 0 then throw new java.io.IOException(s"Failed to open the FIFO watcher's pipe: $errno")
      wakeRead = ends(0)
      wakeWrite = ends(1)
      for fd <- List(wakeRead, wakeWrite) do fcntl.fcntl(fd, fcntl.F_SETFL, fcntl.O_NONBLOCK): Unit
      val thread = new Thread(() => loop(), "gears-fifo-watcher")
      thread.setDaemon(true)
      thread.start()
      started.set(true)
    }
  }

  /** Wakes the watcher thread to rebuild its `select` set (caller holds lock; ignores full wake pipe). */
  private def poke(): Unit = {
    val byte = stackalloc[Byte]()
    unistd.write(wakeWrite, byte, 1.toCSize): Unit
  }

  private def loop(): Unit = {
    var capacity = 16
    var fds = new Array[CInt](capacity)
    var ready = new Array[CInt](capacity)
    var looked = new Array[Watched | Null](capacity)
    val drain = new Array[Byte](64)
    while true do {
      val count = lock.synchronized {
        if watches.size + 1 > capacity then {
          capacity = (watches.size + 1) * 2
          fds = new Array[CInt](capacity)
          ready = new Array[CInt](capacity)
          looked = new Array[Watched | Null](capacity)
        }
        fds(0) = wakeRead
        var i = 1
        for (fd, watched) <- watches do {
          fds(i) = fd
          looked(i) = watched
          i += 1
        }
        i
      }
      val n = select(fds.at(0), count, ready.at(0))
      if n < 0 then {
        val code = errno.errno
        // A descriptor closed without being forgotten: drop those that are not open, rather than fail every wait.
        if code == EBADF then
          lock.synchronized {
            for fd <- watches.keys.toList if fcntl.fcntl(fd, fcntl.F_GETFD, 0) < 0 do watches.remove(fd)
          }
        else if code != EINTR then Thread.sleep(10) // not expected; no busy loop if it is
      } else {
        if ready(0) != 0 then while unistd.read(wakeRead, drain.at(0), drain.length.toCSize) > 0 do ()
        val told = lock.synchronized {
          val readable = mutable.ArrayBuffer.empty[() => Unit]
          var i = 1
          while i < count do {
            // Notify waiters only on EOF (`Ended`), which kqueue does not report. When bytes are available, kqueue
            // already reports readability, so drop the watch without notifying to avoid waking the worker twice.
            // Watches added since `select` began are kept, for the next `select`.
            val watched = looked(i)
            if ready(i) != 0 && watches.get(fds(i)).exists(_ eq watched) then
              watches.remove(fds(i))
              if ready(i) == FifoSelect.Ended then readable ++= watched.nn.owners.values
            i += 1
          }
          readable
        }
        told.foreach(onReadable => onReadable())
      }
    }
  }
}

@extern
private[io] object FifoSelect {

  /** Return flag from `gears_select_readable` indicating readability with zero bytes available (EOF). */
  inline val Ended = 1

  @blocking // it waits, so a collection must not wait for it
  def gears_select_readable(fds: Ptr[CInt], count: CInt, ready: Ptr[CInt]): CInt = extern
}
