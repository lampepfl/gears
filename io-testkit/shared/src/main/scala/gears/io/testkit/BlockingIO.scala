package gears.io.testkit

/** Access the host file-system via portable blocking API's */
private[gears] trait BlockingIO {
  def createTempDirectory(prefix: String): String
  def deleteDirectory(dir: String): Unit
  def write(path: String, bytes: Array[Byte]): Unit
  def readString(path: String): String
  def exists(path: String): Boolean
  def deleteIfExists(path: String): Unit
  def mkfifo(path: String): Int
  def loopbackMtu: Int
}
