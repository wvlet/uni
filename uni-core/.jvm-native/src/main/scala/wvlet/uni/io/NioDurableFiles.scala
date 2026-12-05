/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.io

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
  * Durable and atomic file operations shared by the JVM and Scala Native implementations. Scala
  * Native's javalib maps these java.nio calls to fsync / link / rename on POSIX and to
  * FlushFileBuffers / CreateHardLinkW / MoveFileExW on Windows.
  */
private[io] object NioDurableFiles:

  private val isWindows: Boolean = System
    .getProperty("os.name", "")
    .toLowerCase
    .startsWith("windows")

  private def toNioPath(path: IOPath): Path = Paths.get(path.path)

  /**
    * Maps java.nio's file exceptions to uni's cross-platform ones; other IOExceptions pass through.
    */
  def mapNioErrors[A](body: => A): A =
    try
      body
    catch
      case e: java.nio.file.NoSuchFileException =>
        throw NoSuchFileException(e.getMessage)
      case e: java.nio.file.FileAlreadyExistsException =>
        throw FileAlreadyExistsException(e.getMessage)

  private def createParentDirectories(path: Path): Unit =
    val parent = path.toAbsolutePath.getParent
    if parent != null && !Files.isDirectory(parent) then
      Files.createDirectories(parent)

  private def openOptions(mode: WriteMode): Array[OpenOption] =
    mode match
      case WriteMode.CreateNew =>
        Array(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
      case WriteMode.Create =>
        Array(
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING,
          StandardOpenOption.WRITE
        )
      case WriteMode.Append =>
        Array(StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)

  private def openChannel(path: IOPath, mode: WriteMode): FileChannel = mapNioErrors {
    val nioPath = toNioPath(path)
    createParentDirectories(nioPath)
    FileChannel.open(nioPath, openOptions(mode)*)
  }

  private def writeFully(channel: FileChannel, buf: ByteBuffer): Unit =
    while buf.hasRemaining do
      channel.write(buf)

  /**
    * Writes the content and forces it to the storage device before closing.
    */
  def writeBytesSynced(path: IOPath, content: Array[Byte], mode: WriteMode): Unit =
    val channel = openChannel(path, mode)
    try
      writeFully(channel, ByteBuffer.wrap(content))
      channel.force(true)
    finally
      channel.close()

  /**
    * Opens an OutputStream whose close() forces the written bytes to the storage device.
    */
  def openSyncedStream(path: IOPath, mode: WriteMode): OutputStream = SyncedOutputStream(
    openChannel(path, mode)
  )

  private class SyncedOutputStream(channel: FileChannel) extends OutputStream:
    private var closed = false

    override def write(b: Int): Unit = writeFully(channel, ByteBuffer.wrap(Array(b.toByte)))

    override def write(b: Array[Byte], off: Int, len: Int): Unit = writeFully(
      channel,
      ByteBuffer.wrap(b, off, len)
    )

    override def close(): Unit =
      if !closed then
        closed = true
        try channel.force(true)
        finally channel.close()

  end SyncedOutputStream

  def moveIfAbsent(source: IOPath, target: IOPath): Boolean =
    val src = toNioPath(source)
    val dst = toNioPath(target)
    mapNioErrors {
      if !Files.isRegularFile(src) then
        throw java.nio.file.NoSuchFileException(source.path)
      createParentDirectories(dst)
    }
    val linked =
      try
        Files.createLink(dst, src)
        true
      catch
        case _: java.nio.file.FileAlreadyExistsException =>
          false
        case e: java.nio.file.NoSuchFileException =>
          throw NoSuchFileException(e.getMessage)
        case e: IOException if Files.exists(dst) =>
          // Scala Native on Windows reports a CreateHardLinkW failure, including a lost race for
          // the name, as a plain IOException
          false
    if linked then
      Files.deleteIfExists(src)
    linked

  def atomicReplace(source: IOPath, target: IOPath): Unit =
    val src = toNioPath(source)
    val dst = toNioPath(target)
    mapNioErrors {
      createParentDirectories(dst)
      Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE)
    }

  def syncDirectory(path: IOPath): Unit =
    // Windows cannot open a directory as a FileChannel; NTFS journals directory entries itself
    if !isWindows then
      mapNioErrors {
        val channel = FileChannel.open(toNioPath(path), StandardOpenOption.READ)
        try channel.force(true)
        finally channel.close()
      }

end NioDurableFiles
