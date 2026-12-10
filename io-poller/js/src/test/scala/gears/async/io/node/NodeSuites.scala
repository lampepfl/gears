package gears.async.io
package node

import gears.async.Future
import gears.async.io.node.host.Addresses
import gears.async.io.node.internal.Os
import gears.async.io.testkit.*
import gears.io.testkit.SimpleIOChecks
import gears.io.testkit.SimpleIOIpStreamChecks
import gears.io.testkit.SimpleIOResolveChecks

import scala.scalajs.js

/** Testkit contract suites for `NodeBackend` (each suite sees only the capabilities required by its contracts).
  *
  * Four contracts are omitted because Node.js cannot support them:
  *   - `PipeContract`: Node has no standalone OS `Pipes` (stream contracts run over TCP and `NodeMemoryStreamSuite`,
  *     while general single-use/slot checks are covered by `IpStreamContract`).
  *   - `BlockingContract`: Scala.js is single-threaded and cannot offload blocking work or use `Thread.sleep`/latches.
  *   - `UnixDatagramContract`: Node's `dgram` supports UDP only.
  *   - `ThreadedTimerContract`: Scala.js has no threads; `NodeDeadlineSuite` covers external JS callback updates.
  *
  * `NodeCapabilitySuite` verifies compile-time rejection of unsupported capabilities. Six individual tests skip via
  * `assume` for socket options unsupported by Node (see `Options`): TCP keepalive timings, stream/datagram `ReusePort`,
  * datagram `DontFragment`, and Unix stream buffer sizes.
  */
class NodeContractSuite extends OpsContract with NodeSuite {
  val backend: Backend = NodeBackend
}

/** Compile-time negative tests ensuring unsupported capabilities fail to compile against `NodeBackend`. */
class NodeCapabilitySuite extends munit.FunSuite {
  test("a program over the Node.js backend cannot ask for pipes, blocking ops or Unix datagram sockets") {
    assert(compileErrors("val backend: Backend { type Interface <: Pipes } = NodeBackend").nonEmpty)
    assert(compileErrors("val backend: Backend { type Interface <: Blocking } = NodeBackend").nonEmpty)
    assert(compileErrors("val backend: Backend { type Interface <: UnixDatagrams } = NodeBackend").nonEmpty)
    assert(compileErrors("val backend: Backend { type Interface <: Fifos & RegularFiles } = NodeBackend").isEmpty)
  }
}

/** Runs `StreamContract` over in-memory streams (`MemoryStreamFixture`) without OS sockets. */
class NodeMemoryStreamSuite extends StreamContract with MemoryStreamFixture with NodeSuite {
  val backend: NodeBackend.type = NodeBackend

}

/** Runs the same stream contracts using TCP. */
class NodeSocketStreamSuite extends StreamContract with IpStreamFixture with NodeSuite {
  val backend: Backend { type Interface <: IpStreams } = NodeBackend
}

class NodeIpStreamSuite extends IpStreamContract with NodeSuite {
  val backend: Backend { type Interface <: IpStreams } = NodeBackend

}

class NodeSimpleIOSocketSuite extends SimpleIOChecks with IpStreamFixture with NodeSuite {
  val backend: Backend { type Interface <: IpStreams } = NodeBackend
}

class NodeSimpleIOIpStreamSuite extends SimpleIOIpStreamChecks with NodeSuite {
  val backend: Backend { type Interface <: IpStreams } = NodeBackend
}

class NodeIpDatagramSuite extends IpDatagramContract with NodeSuite {
  val backend: Backend { type Interface <: IpDatagrams } = NodeBackend
}

class NodeUnixStreamSuite extends UnixStreamContract with NodeSuite {
  val backend: Backend { type Interface <: UnixStreams } = NodeBackend
}

class NodeFileSuite extends FileContract with NodeSuite {
  val backend: Backend { type Interface <: RegularFiles } = NodeBackend
}

class NodeResolveSuite extends ResolveContract with NodeSuite {
  val backend: Backend { type Interface <: Resolving } = NodeBackend

  /** Collects local link-local IPv6 addresses formatted with their network interface name as zone ID. */
  override protected def namedScopedAddresses: List[(String, IpAddress)] =
    (for
      (name, addresses) <- Os.networkInterfaces().iterator
      address <- addresses.iterator
      if js.typeOf(address.scopeid) == "number" && address.scopeid.asInstanceOf[Int] > 0
      unscoped <- Option(Addresses.parse(address.address.asInstanceOf[String]))
      if unscoped.protocol == Protocol.IPv6
    yield (name, IpAddress(Protocol.IPv6, unscoped.bytes, address.scopeid.asInstanceOf[Int])))
      .nextOption()
      .toList
      .flatMap { (name, expected) =>
        val compressed = IpAddress(Protocol.IPv6, expected.bytes).toString
        val expanded =
          expected.bytes.grouped(2).map(pair => f"${pair(0) & 0xff}%02x${pair(1) & 0xff}%02x").mkString(":")
        List(s"$compressed%$name", s"$expanded%$name", s"[$compressed%$name]").map(_ -> expected)
      }
}

class NodeSimpleIOResolveSuite extends SimpleIOResolveChecks with NodeSuite {
  val backend: Backend { type Interface <: Resolving } = NodeBackend
}

class NodeFifoSuite extends FifoContract with NodeSuite {
  val backend: Backend { type Interface <: Fifos } = NodeBackend

}

class NodeFifoFileSuite extends FifoFileContract with NodeSuite {
  val backend: Backend { type Interface <: Fifos & RegularFiles } = NodeBackend
}

class NodeProgramEndSuite extends ProgramEndContract with NodeSuite {
  val backend: Backend { type Interface <: IpStreams } = NodeBackend
}
