package gears.async.io
package testkit

/** Lightweight wrapper around a host filesystem path string (used by `FileSystemFixture.withTempDir` instead of
  * `java.nio.file.Path`, which is unavailable on Scala.js).
  */
final class HostPath(path: String) {

  /** Resolves child `name` under this directory path. */
  def resolve(name: String): HostPath = new HostPath(s"$path/$name")

  override def toString: String = path
}

/** Synchronous host filesystem helpers used by tests and demos outside the backend under test (`java.nio.file` on
  * JVM/Scala Native, Node's `fs` on Scala.js). All operations are blocking and throw `IOException` on failure.
  */
object HostFiles {

  /** Creates and returns a new empty temporary directory with the given `prefix`. */
  def createTempDirectory(prefix: String): HostPath = new HostPath(PlatformFiles.createTempDirectory(prefix))

  /** Recursively deletes `dir` and its contents if it exists. */
  def deleteDirectory(dir: HostPath): Unit = PlatformFiles.deleteDirectory(dir.toString)

  /** Creates or overwrites `path` with `bytes`. */
  def write(path: HostPath, bytes: Array[Byte]): Unit = PlatformFiles.write(path.toString, bytes)

  /** Reads the entire file at `path` as UTF-8 text. */
  def readString(path: HostPath): String = PlatformFiles.readString(path.toString)

  /** Returns `true` if any filesystem entry exists at `path`. */
  def exists(path: HostPath): Boolean = PlatformFiles.exists(path.toString)

  /** Returns `true` if any filesystem entry exists at `path`. */
  def exists(path: String): Boolean = PlatformFiles.exists(path)

  /** Deletes the file at `path` if it exists. */
  def deleteIfExists(path: String): Unit = PlatformFiles.deleteIfExists(path)

  /** Runs `command` as a host process with no input and its output discarded, and returns its exit code. */
  def run(command: List[String]): Int = PlatformFiles.run(command)

  /** Creates a FIFO at `path` using the host's `mkfifo` command and returns its exit code. */
  def mkfifo(path: HostPath): Int = PlatformFiles.mkfifo(path.toString)

  /** Returns the loopback interface MTU, or `-1` if unavailable on this platform. */
  def loopbackMtu: Int = PlatformFiles.loopbackMtu
}
