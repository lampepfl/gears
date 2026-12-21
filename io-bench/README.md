# io-bench

Scenarios over every capability of the I/O interface, run over this branch's backends and, for comparison, over
another branch's.

## What is here

- `shared/` has `CapBench`: the scenarios, written against the interface alone, so the same source runs over any
  backend. Each prints one line, `bench: <name> <ops> ops <seconds> s <microseconds> us/op`.
- `jvm/`, `native/` and `js/` have each platform's buffers (`BenchPlatform`) and its `BenchMain`, which runs `CapBench`
  over this branch's backends: `NioBackend` and `NioPoolBackend` on the JVM, `EventPollingBackend` and, on Linux,
  `UringBackend` on Scala Native, `NodeBackend` on Scala.js. `jvm-native/` and `js/` have what the bench asks of the
  system beside the backend (`BenchFiles`).
- `other/` has the `BenchMain`s and the build definition for the branch compared against, `async-io-backends`, whose
  backends are started differently. They are not built here.
- `compare/` has `Compare`, which builds and runs both sides and writes the comparison.
- `redis/` drives the bench's session cache, served by each backend with `--serve <port>`, with `redis-benchmark`,
  beside Redis itself.
- `results/` has the comparisons that were run, as Markdown.

## Running one side

```
sbt "ioCapBenchJVM/run --backend threads --workers 4 --scale 0.5 --repeat 5"
sbt "ioCapBenchJVM/run --backend pool --workers 4 --scenarios pipe-pingpong,tcp-pingpong"

sbt ioCapBenchNative/nativeLink
target/out/native0.5/scala-3.9.0/iocapbench/iocapbench --workers 4
target/out/native0.5/scala-3.9.0/iocapbench/iocapbench --backend uring --workers 4

sbt ioCapBenchJS/fullLinkJS
node target/out/sjs1/scala-3.9.0/iocapbench/iocapbench-opt/main.js --scenarios tcp-pingpong,udp-pingpong
```

`--scale` multiplies every scenario's count, `--repeat` runs the scenarios that many times in one process, and
`--connections` is how many pairs the concurrent scenarios run (64 unless given). A scenario that needs a capability
the backend lacks is skipped: FIFOs and Unix datagram sockets on the JVM; pipes, blocking calls and Unix datagram
sockets on Node.js, which needs version 26 or later.

The bench is linked with Scala Native's release, the one the build selects. `SCALA_NATIVE_NIGHTLY=1` links it with a
nightly instead (`project/plugins.sbt` names it), to compare the release with what is to come:
`SCALA_NATIVE_NIGHTLY=1 sbt --server ioCapBenchNative/nativeLink`. sbt reads that as a JVM of its starts, and `sbt`
alone is a thin client of whatever server is running for the directory, an IDE's as likely as not, started without it:
`sbt --server` is a JVM of its own, and the build refuses to load in a server that was started the other way. The
results of 2026-11-19 named for the nightly were measured with the one of that time, when the release was 0.5.12,
whose multithreaded release builds crashed.

## Comparing with another branch

From the root of the repository:

```
scala-cli run io-bench/compare -- --out io-bench/results/<name>.md
scala-cli run io-bench/compare -- --help
```

`Compare` checks the other branch out in a worktree under `target/io-bench-compare`, copies this bench into it with
that branch's `BenchMain`s, builds both sides, runs each configuration and writes a table for each platform. It
restarts sbt's server with its own environment, `SCALA_NATIVE_NIGHTLY` included if it is set, and shuts it down when
it is done. A full run takes about an hour. `--uring` adds a column for this branch's io_uring backend to the Scala
Native table, on Linux.

On the JVM a configuration is one process that repeats the scenarios, with the first repeats dropped as warm-up. On
Scala Native a configuration is run several times. Each figure is a median, from one machine with other programs
running: differences under about a tenth are within its noise.
