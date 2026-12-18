package gears.async.io
package testkit

import munit.FunSuite

/** Checks that a process told to end cancels the programs it runs (`Io.run`), and ends once they have unwound.
  *
  * The check needs a separate process to signal, so it runs the backend's demo application (`DemoCommands`) with the
  * `wait-to-end` command. A backend's suite says how to start that application (`application`) and which of its
  * backends to check (`backends`).
  *
  * A Node script starts the process and sends the signal, on every platform, so Node is needed to run this.
  */
trait TerminationContract extends FunSuite {

  /** The command line that starts the demo application; the demo's command is appended. */
  def application: List[String]

  /** The `--backend` names to check. */
  def backends: List[String]

  /** The signals that tell a process to end, with their numbers. */
  def signals: List[(String, Int)] = List("SIGTERM" -> 15, "SIGINT" -> 2, "SIGHUP" -> 1)

  /** The Node executable that runs the driver script. */
  def node: String = "node"

  // Starts the program with its output going to the file named first, waits for it to print `ready`, sends it the
  // signal, and exits with its exit code. If a signal killed it, the code is 128 plus the signal's number, as a shell
  // reports it. The program is given `grace` milliseconds to unwind in (`GEARS_TERMINATION_GRACE_MILLIS`), and is killed
  // if it is still running 20 s after the signal, which gives 137.
  private val Driver =
    """const { spawn } = require("node:child_process");
      |const fs = require("node:fs");
      |const os = require("node:os");
      |const [out, signal, grace, ...command] = process.argv.slice(1);
      |const said = fs.openSync(out, "w");
      |const env = { ...process.env, GEARS_TERMINATION_GRACE_MILLIS: grace };
      |const child = spawn(command[0], command.slice(1), { stdio: ["ignore", said, said], env });
      |const began = Date.now();
      |const watch = setInterval(() => {
      |  if (fs.readFileSync(out, "utf8").includes("ready") || Date.now() - began > 30000) {
      |    clearInterval(watch);
      |    child.kill(signal);
      |    setTimeout(() => child.kill("SIGKILL"), 20000).unref();
      |  }
      |}, 20);
      |child.on("exit", (code, killedBy) => {
      |  clearInterval(watch);
      |  process.exit(code !== null ? code : 128 + os.constants.signals[killedBy]);
      |});
      |""".stripMargin

  /** Runs `wait-to-end` over the backend `name`, waiting as `how` says, and sends it `signal`: returns its exit code
    * and what it printed. The program has `grace` milliseconds to unwind in.
    */
  private def told(name: String, how: String, signal: String, grace: Long = 10000): (Int, List[String]) = {
    val dir = HostFiles.createTempDirectory("gears-termination")
    try {
      val said = dir.resolve("said.txt")
      val program = application ++ List("wait-to-end", "--how", how, "--backend", name)
      val status = HostFiles.run(List(node, "-e", Driver, said.toString, signal, grace.toString) ++ program)
      (status, HostFiles.readString(said).linesIterator.toList)
    } finally HostFiles.deleteDirectory(dir)
  }

  // What the program itself prints, of all that its process does: a backend may print warnings of its own.
  private def said(lines: List[String]): List[String] =
    lines.filter(Set("ready", "computed", "unwound", "went on", "returned"))

  for
    name <- backends
    (signal, number) <- signals
  do {
    test(s"a process sent $signal cancels its program, which unwinds and does not return ($name)") {
      val (status, lines) = told(name, "await", signal)
      assertEquals(said(lines), List("ready", "unwound"))
      assertEquals(status, 128 + number)
    }

    test(s"a program that is computing when its process is sent $signal is cancelled at its next await ($name)") {
      val (status, lines) = told(name, "busy", signal)
      assertEquals(said(lines), List("ready", "computed", "unwound"))
      assertEquals(status, 128 + number)
    }

    test(
      s"a program that computes without end is cancelled where it yields, when its process is sent $signal ($name)"
    ) {
      val (status, lines) = told(name, "yields", signal)
      assertEquals(said(lines), List("ready", "unwound"))
      assertEquals(status, 128 + number)
    }
  }

  for name <- backends do
    test(s"a program that cannot be cancelled is left behind once its time to unwind is out ($name)") {
      val grace = 2000L
      val began = System.nanoTime()
      val (status, lines) = told(name, "stuck", "SIGTERM", grace)
      val took = (System.nanoTime() - began) / 1000000
      assertEquals(said(lines), List("ready"))
      assert(lines.exists(_.contains("still running")), s"nothing said that a program was left behind: $lines")
      assertEquals(status, 128 + 15)
      assert(took >= grace, s"the process ended after $took ms, before the program's $grace ms were out")
    }
}
