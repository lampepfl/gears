import gears.async.AsyncOperations.*
import gears.async.default.given
import gears.async.{
  Async,
  BufferedChannel,
  Channel,
  ChannelCancelledException,
  ChannelClosedException,
  ChannelMultiplexer,
  Future,
  Listener,
  SyncChannel,
  Task,
  TaskSchedule,
  UnboundedChannel
}

import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.Stepper.UnboxingFloatStepper
import scala.collection.mutable
import scala.collection.mutable.{ArrayBuffer, Set}
import scala.concurrent.ExecutionContext
import scala.util.Random
import scala.util.{Failure, Success, Try}

import Future.zip

class ChannelBehavior extends munit.FunSuite {

  given ExecutionContext = ExecutionContext.global

  test("sending is blocking in SyncChannel") {
    Async.fromSync:
      val c = SyncChannel[Int]()
      var touched = false
      val f1 = Future:
        c.send(10)
        assertEquals(touched, true)

      sleep(500)
      touched = true
      val f2 = Future:
        c.read()

      f1.awaitResult
      f2.awaitResult
  }

  test("sending is nonblocking in empty BufferedChannel") {
    Async.fromSync:
      val c = BufferedChannel[Int](1)
      var touched = false
      val f1 = Future:
        c.send(10)
        assertEquals(touched, false)

      sleep(500)
      touched = true
      val f2 = Future:
        c.read()

      f1.awaitResult
      f2.awaitResult
  }

  test("sending is blocking in full BufferedChannel") {
    Async.fromSync:
      val c = BufferedChannel[Int](3)
      var touched = false
      val f1 = Future:
        c.send(10)
        assertEquals(touched, false)
        c.send(10)
        assertEquals(touched, false)
        c.send(10)
        assertEquals(touched, true)

      sleep(500)
      touched = true
      val f2 = Future:
        c.read()

      f1.awaitResult
      f2.awaitResult
  }

  test("read blocks until value is available in SyncChannel") {
    Async.fromSync:
      val c = SyncChannel[Int]()
      var touched = false
      val f1 = Future:
        sleep(1000)
        c.send(10)

      val f11 = Future:
        sleep(500)
        touched = true

      val f2 = Future:
        c.read()
        assertEquals(touched, true)

      f1.awaitResult
      f11.awaitResult
      f2.awaitResult
  }

  test("read blocks until value is available in BufferedChannel") {
    Async.fromSync:
      val c = BufferedChannel[Int](3)
      var touched = false
      val f1 = Future:
        sleep(1000)
        c.send(10)

      val f11 = Future:
        sleep(500)
        touched = true

      val f2 = Future:
        c.read()
        assertEquals(touched, true)

      f1.awaitResult
      f11.awaitResult
      f2.awaitResult
  }

  test("values arrive in order") {
    Async.fromSync {
      for c <- getChannels do
        val f1 = Future:
          for (i <- 0 to 1000)
            c.send(i)

        val f2 = Future:
          for (i <- 2000 to 3000)
            c.send(i)

        val f3 = Future:
          for (i <- 4000 to 5000)
            c.send(i)

        var i1 = 0
        var i2 = 2000
        var i3 = 4000

        for (i <- 1 to (3 * 1001)) {
          val got = c.read().right.get
          if (i1 == got) {
            i1 += 1
          } else if (i2 == got) {
            i2 += 1
          } else if (i3 == got) {
            i3 += 1
          } else assert(false)
        }

        assertEquals(i1, 1001)
        assertEquals(i2, 3001)
        assertEquals(i3, 5001)
    }
  }

  test("reading a closed channel returns Failure(ChannelClosedException)") {
    Async.fromSync:
      val channels = getChannels
      channels.foreach(_.close())
      for c <- channels do
        c.read() match {
          case Left(_) => ()
          case _       => assert(false)
        }
  }

  test("writing to a closed channel throws ChannelClosedException") {
    Async.fromSync:
      val channels = getChannels
      channels.foreach(_.close())
      for c <- channels do
        var thrown = false
        try {
          c.send(1)
        } catch {
          case _: ChannelClosedException => thrown = true
        }
        assertEquals(thrown, true)
  }

  test("what was sent before a channel is closed can still be read") {
    Async.fromSync:
      for c <- List(BufferedChannel[Int](3), UnboundedChannel[Int]()) do
        for i <- 1 to 3 do c.send(i)
        c.close()
        intercept[ChannelClosedException](c.send(4))
        for i <- 1 to 3 do assertEquals(c.read(), Right(i))
        assertEquals(c.read(), Left(Channel.Closed))
        assertEquals(c.read(), Left(Channel.Closed))
  }

  test("a send that waits when the channel is closed finishes once there is a reader for it") {
    Async.fromSync:
      for c <- List(SyncChannel[Int](), BufferedChannel[Int](1)) do
        c.sendSource(1).poll() // fills the buffer, if there is one
        val held = c match
          case _: BufferedChannel[?] => List(1)
          case _                     => Nil
        var sent = List.empty[Either[Channel.Closed, Unit]]
        for i <- 2 to 3 do c.sendSource(i).onComplete(Listener.acceptingListener((result, _) => sent ::= result))
        c.close()
        assertEquals(sent, Nil)
        intercept[ChannelClosedException](c.send(4))
        for i <- held ++ List(2, 3) do assertEquals(c.read(), Right(i))
        assertEquals(sent, List(Right(()), Right(())))
        assertEquals(c.read(), Left(Channel.Closed))
  }

  test("cancelling a closed channel fails the senders that still wait") {
    val c = BufferedChannel[Int](1)
    c.sendSource(1).poll()
    var sent: Option[Either[Channel.Closed, Unit]] = None
    c.sendSource(2).onComplete(Listener.acceptingListener((result, _) => sent = Some(result)))
    c.close()
    assertEquals(sent, None)
    c.cancel()
    assertEquals(sent, Some(Left(Channel.Cancelled)))
    assertEquals(c.readSource.poll(), Some(Left(Channel.Cancelled)))
  }

  test("a sender that waits on a closed channel may still withdraw") {
    val c = SyncChannel[Int]()
    val source = c.sendSource(1)
    val listener = Listener.acceptingListener[Either[Channel.Closed, Unit]]((_, _) => fail("it had withdrawn"))
    source.onComplete(listener)
    c.close()
    source.dropListener(listener)
    assertEquals(c.readSource.poll(), Some(Left(Channel.Closed)))
  }

  test("cancelling a channel drops what it holds, and fails the senders") {
    Async.fromSync:
      for close <- List(false, true) do
        for c <- List(BufferedChannel[Int](2), UnboundedChannel[Int]()) do
          c.send(1)
          c.send(2)
          if close then c.close()
          c.cancel()
          assertEquals(c.read(), Left(Channel.Cancelled))
          intercept[ChannelCancelledException](c.send(3))
          c.close()
          assertEquals(c.read(), Left(Channel.Cancelled))
  }

  test("a channel that was closed and read to its end stays closed when it is cancelled") {
    Async.fromSync:
      for c <- getChannels do
        val sending = Future(c.send(1))
        assertEquals(c.read(), Right(1))
        sending.await
        c.close()
        c.cancel()
        assertEquals(c.read(), Left(Channel.Closed))
        val failure = intercept[ChannelClosedException](c.send(2))
        assert(!failure.isInstanceOf[ChannelCancelledException])
  }

  test("a channel that fails gives what it holds, then the failure, to readers and senders") {
    Async.fromSync:
      val failure = new RuntimeException("no more")
      val failed = Left(Channel.Failed(failure))
      for c <- List(BufferedChannel[Int](2), UnboundedChannel[Int]()) do
        c.send(1)
        c.send(2)
        c.fail(failure)
        c.close() // the first end is the one that is told
        c.fail(new RuntimeException("again"))
        val refused = intercept[ChannelClosedException](c.send(3))
        assertEquals(refused.getCause, failure)
        assertEquals(c.read(), Right(1))
        assertEquals(c.read(), Right(2))
        assertEquals(c.read(), failed)
        c.cancel() // nothing is lost by it now
        assertEquals(c.read(), failed)
  }

  test("a channel that fails tells the readers that wait, and lets the sends that wait finish") {
    val failure = new RuntimeException("no more")
    for c <- getChannels do
      var got: Option[Either[Channel.Closed, Int]] = None
      c.readSource.onComplete(Listener.acceptingListener((result, _) => got = Some(result)))
      c.fail(failure)
      assertEquals(got, Some(Left(Channel.Failed(failure))))
    val c = SyncChannel[Int]()
    var sent: Option[Either[Channel.Closed, Unit]] = None
    c.sendSource(1).onComplete(Listener.acceptingListener((result, _) => sent = Some(result)))
    c.fail(failure)
    assertEquals(sent, None)
    assertEquals(c.readSource.poll(), Some(Right(1)))
    assertEquals(sent, Some(Right(())))
    assertEquals(c.readSource.poll(), Some(Left(Channel.Failed(failure))))
  }

  test("a channel that is closed or cancelled does not fail after that") {
    val closed = SyncChannel[Int]()
    closed.close()
    closed.fail(new RuntimeException("late"))
    assertEquals(closed.readSource.poll(), Some(Left(Channel.Closed)))
    val cancelled = SyncChannel[Int]()
    cancelled.cancel()
    cancelled.fail(new RuntimeException("late"))
    assertEquals(cancelled.readSource.poll(), Some(Left(Channel.Cancelled)))
  }

  test("sendImmediately tells a cancelled channel from a closed one") {
    val closed = UnboundedChannel[Int]()
    closed.close()
    val failure = intercept[ChannelClosedException](closed.sendImmediately(1))
    assert(!failure.isInstanceOf[ChannelCancelledException])
    val cancelled = UnboundedChannel[Int]()
    cancelled.cancel()
    intercept[ChannelCancelledException](cancelled.sendImmediately(1))
  }

  test("cancelling a channel ends the readers that wait") {
    for c <- getChannels do
      var got: Option[Either[Channel.Closed, Int]] = None
      c.readSource.onComplete(Listener.acceptingListener((result, _) => got = Some(result)))
      c.cancel()
      assertEquals(got, Some(Left(Channel.Cancelled)))
  }

  test("a sender that is told of a cancelled channel may use it at once") {
    val c = SyncChannel[Int]()
    var again = List.empty[Option[Either[Channel.Closed, Unit]]]
    for i <- 1 to 2 do
      c.sendSource(i).onComplete(Listener.acceptingListener((_, _) => again ::= c.sendSource(3).poll()))
    c.cancel()
    assertEquals(again, List.fill(2)(Some(Left(Channel.Cancelled))))
  }

  test("closing a channel ends the readers that wait") {
    for c <- getChannels do
      var got: Option[Either[Channel.Closed, Int]] = None
      c.readSource.onComplete(Listener.acceptingListener((result, _) => got = Some(result)))
      assertEquals(got, None)
      c.close()
      assertEquals(got, Some(Left(Channel.Closed)))
  }

  test("every send that succeeds is read, whenever the channel is closed") {
    Async.fromSync:
      for c <- List(SyncChannel[Int](), BufferedChannel[Int](4), UnboundedChannel[Int]()) do
        val accepted = AtomicInteger(0)
        val senders = (1 to 4).map: _ =>
          Future:
            try
              for i <- 1 to 1000 do
                c.send(i)
                if accepted.incrementAndGet() == 500 then c.close()
            catch case _: ChannelClosedException => ()
        var read = 0
        while c.read().isRight do read += 1
        senders.awaitAll
        assertEquals(read, accepted.get())
  }

  test("send a lot of values via a channel and check their sum") {
    Async.fromSync:
      for (c <- getChannels) {
        var sum = 0L
        val f1 = Future:
          for (i <- 1 to 10000)
            c.send(i)

        val f2 = Future:
          for (i <- 1 to 10000)
            sum += c.read().right.get

        f2.awaitResult
        assertEquals(sum, 50005000L)
      }
  }

  test("multiple writers, multiple readers") {
    Async.fromSync:
      for (c <- getChannels) {
        val f11 = Future:
          for (i <- 1 to 10000)
            c.send(i)

        val f12 = Future:
          for (i <- 1 to 10000)
            c.send(i)

        val f13 = Future:
          for (i <- 1 to 10000)
            c.send(i)

        val gotCount = AtomicInteger(0)

        val f21 = Future:
          sleep(2000)
          while (gotCount.get() <= 30000 - 2) {
            c.read()
            gotCount.incrementAndGet()
            sleep(1)
          }

        val f22 = Future:
          sleep(1000)
          while (gotCount.get() <= 30000 - 2) {
            c.read()
            gotCount.incrementAndGet()
          }

        f21.awaitResult
        f22.awaitResult
        while (gotCount.get() < 30000) {
          c.read()
          gotCount.incrementAndGet()
        }
        f11.awaitResult
        f12.awaitResult
        f13.awaitResult
      }
  }

  test("race reads") {
    Async.fromSync:
      val channels = (0 until 1000).map(_ => SyncChannel[Int]()).toArray
      val sends = channels.toIterator.zipWithIndex.foreach { case (ch, idx) =>
        Future { ch.send(idx) }
      }
      val race = Async.race(
        (0 until 100).map(i =>
          Async.race((10 * i until 10 * i + 10).map(idx => channels(idx).readSource.transformValuesWith(_.right.get))*)
        )*
      )
      var sum = 0
      for i <- 0 until 1000 do sum += race.awaitResult
      assertEquals(sum, (0 until 1000).sum)
  }

  test("unbounded channels with sync sending") {
    val ch = UnboundedChannel[Int]()
    for i <- 0 to 10 do ch.sendImmediately(i)
    Async.fromSync:
      for i <- 0 to 10 do assertEquals(ch.read().right.get, i)
      ch.close()
      try {
        ch.sendImmediately(0)
        assert(false)
      } catch {
        case _: ChannelClosedException => ()
      }
  }

  test("race sends") {
    Async.fromSync:
      val ch = SyncChannel[Int]()
      var timesSent = 0
      val race = Async.race(
        (for i <- 0 until 1000 yield ch.sendSource(i))*
      )
      Future {
        while race.awaitResult.isRight do {
          timesSent += 1
        }
      }
      for i <- 0 until 10 do {
        ch.read().right.get
      }
      sleep(100)
      assertEquals(timesSent, 10)
  }

  test("race syntax") {
    Async.fromSync:
      val a = SyncChannel[Int]()
      val b = SyncChannel[Int]()

      Future { a.send(0) }
      Future { assertEquals(b.read().right.get, 10) }
      var valuesSent = 0
      for i <- 1 to 2 do
        Async.select(
          a.readSource.handle: v =>
            assertEquals(v, Right(0)),
          b.sendSource(10)
            .handle: v =>
              assert(v.isRight)
              valuesSent += 1
              assertEquals(valuesSent, 1)
        )

      a.close()
      b.close()
      assert(Async.race(a.readSource, b.readSource).awaitResult.isLeft)
  }

  test("ChannelMultiplexer multiplexes - all subscribers read the same stream") {
    Async.fromSync:
      val m = ChannelMultiplexer[Int]()
      val c = SyncChannel[Int]()
      m.addPublisher(c)

      val receivers = (1 to 3).map { _ =>
        val cr = SyncChannel[Try[Int]]()
        m.addSubscriber(cr)
        () =>
          (ac: Async) ?=>
            val l = ArrayBuffer[Int]()
            for i <- 1 to 4 do l += cr.read().right.get.get
            assertEquals(l, ArrayBuffer[Int](1, 2, 3, 4))
      }

      Future { m.run() }
      Future {
        for i <- 1 to 4 do c.send(i)
      }

      receivers.map(v => Future(v())).awaitAll
  }

  test("ChannelMultiplexer multiple readers and writers") {
    Async.fromSync:
      val m = ChannelMultiplexer[Int]()

      val sendersCount = 3
      val sendersMessage = 4
      val receiversCount = 3

      val senders = (0 until sendersCount).map { idx =>
        val cc = SyncChannel[Int]()
        m.addPublisher(cc)
        () =>
          (ac: Async) ?=>
            for (i <- 0 until sendersMessage)
              cc.send(i)
            m.removePublisher(cc)
      }

      val receivers = (0 until receiversCount).map { idx =>
        val cr = SyncChannel[Try[Int]]()
        m.addSubscriber(cr)
        () =>
          (ac: Async) ?=>
            sleep(idx * 500)
            var sum = 0
            for (i <- 0 until sendersCount * sendersMessage) {
              sum += cr.read().right.get.get
            }
            assertEquals(sum, sendersMessage * (sendersMessage - 1) / 2 * sendersCount)
      }
      Future { m.run() }

      (senders ++ receivers)
        .map(v => Future(v()))
        .awaitAll
  }

  test("select over two channels does not deadlock with their senders completing it from either") {
    // A select in a future, whose wait has a lock of its own, dropped its listener from its other sources while still
    // holding that lock: a sender pairing with it on one channel then waited for the other channel, whose own sender
    // held that channel while waiting for the listener's lock.
    Async.fromSync:
      val rounds = 2000
      val a = SyncChannel[Int]()
      val b = SyncChannel[Int]()
      val senders = Seq(a, b).map(c => Future { for i <- 1 to rounds do c.send(i) })
      val reader = Future {
        for _ <- 1 to 2 * rounds do Async.select(a.readSource.handle(_ => ()), b.readSource.handle(_ => ()))
      }
      (reader +: senders).awaitAll
  }

  def getChannels = List(SyncChannel[Int](), BufferedChannel[Int](1024), UnboundedChannel[Int]())
}
