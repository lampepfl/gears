package gears.async.io
package nio

import gears.async.io.shareable.HandleOwner

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.NonReadableChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Blocking file I/O helpers over JDK `FileChannel`s. Must only be called on threads permitted to block, never directly
  * on an I/O worker thread.
  */
private[nio] object NioFiles {

  /** Opens an existing regular file at `path` (rejecting missing or non-regular files). */
  def open(path: String, write: Boolean, owner: HandleOwner): NioFile = {
    val file = Path.of(path)
    if !Files.isRegularFile(file) then throw new IOException(s"Not a regular file: $path")
    val channel = FileChannel.open(file, if write then StandardOpenOption.WRITE else StandardOpenOption.READ)
    try new NioFile(channel, owner)
    catch
      case failure: Throwable =>
        channel.close()
        throw failure
  }

  /** Translates `NonReadableChannelException`/`NonWritableChannelException` into `IOException` so mismatched access
    * modes fail consistently as I/O errors.
    */
  private inline def asIo[T](inline body: T): T =
    try body
    catch
      case _: NonReadableChannelException => throw new IOException("The file was opened for writing, not reading")
      case _: NonWritableChannelException => throw new IOException("The file was opened for reading, not writing")

  /** Reads from `file` at `offset` into `buf` (advancing its position). Returns bytes read, or `0` at EOF. */
  def readAt(file: NioFile, buf: ByteBuffer, offset: Long): Int = asIo(Math.max(file.file.read(buf, offset), 0))

  /** Writes from `buf` (advancing its position) to `file` at `offset`. Returns bytes written. */
  def writeAt(file: NioFile, buf: ByteBuffer, offset: Long): Int = asIo(file.file.write(buf, offset))

  def sync(file: NioFile): Unit = file.file.force(true)
}
