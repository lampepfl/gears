package gears.async.io.bench

/** Synchronous host filesystem helpers for benchmarks on JVM and Scala Native. */
object BenchFiles {
  def makeDirectory(path: String): Unit = { val _ = new java.io.File(path).mkdirs() }

  def remove(path: String): Unit = { val _ = new java.io.File(path).delete() }

  /** Writes a file of `size` zero bytes at `path`. */
  def writeZeros(path: String, size: Int): Unit = {
    val _ = java.nio.file.Files.write(java.nio.file.Paths.get(path), new Array[Byte](size))
  }

  def makeFifo(path: String): Unit =
    if new ProcessBuilder("mkfifo", path).start().waitFor() != 0 then throw new java.io.IOException(s"mkfifo $path")

  def environment(name: String): String | Null = System.getenv(name)
}
