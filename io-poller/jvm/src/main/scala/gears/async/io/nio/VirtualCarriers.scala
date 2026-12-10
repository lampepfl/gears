package gears.async.io.nio

import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.Executor
import java.util.concurrent.ThreadFactory

/** Accesses internal `java.lang` APIs to mount virtual threads on a custom executor and query the current carrier
  * thread. Requires `--add-opens java.base/java.lang=ALL-UNNAMED`.
  */
private[nio] object VirtualCarriers {
  inline val Opens = "--add-opens java.base/java.lang=ALL-UNNAMED"

  private def opened[A](what: String)(get: => A): A =
    try get
    catch
      case failure: (ReflectiveOperationException | RuntimeException) =>
        throw new UnsupportedOperationException(
          s"Running virtual threads on the pool's workers needs $what, which the JDK opens only with $Opens",
          failure
        )

  private lazy val builder = opened("ThreadBuilders.VirtualThreadBuilder(Executor)") {
    val constructor =
      Class.forName("java.lang.ThreadBuilders$VirtualThreadBuilder").getDeclaredConstructor(classOf[Executor])
    constructor.setAccessible(true)
    constructor
  }

  private lazy val carrier: MethodHandle = opened("Thread.currentCarrierThread") {
    MethodHandles
      .privateLookupIn(classOf[Thread], MethodHandles.lookup())
      .findStatic(classOf[Thread], "currentCarrierThread", MethodType.methodType(classOf[Thread]))
  }

  /** Validates upfront that internal virtual-thread APIs are accessible, throwing with instructions if not. */
  def check(): Unit = {
    builder
    carrier: Unit
  }

  /** Creates a `ThreadFactory` for virtual threads whose continuations are scheduled on `executor`. */
  def factory(executor: Executor): ThreadFactory =
    builder.newInstance(executor).asInstanceOf[Thread.Builder.OfVirtual].name("gears-io-", 0L).factory()

  /** Returns the platform thread currently executing the caller (the carrier if virtual, else the thread itself). */
  def currentCarrier(): Thread = carrier.invokeExact(): Thread
}
