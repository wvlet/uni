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

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.*

/**
  * [[FileHandle]] over a FileChannel. Scala Native's javalib maps its positional calls to pread /
  * pwrite / ftruncate, `force(false)` to fdatasync, and `force(true)` to fsync, and uses
  * FlushFileBuffers on Windows.
  */
private[io] class NioFileHandle(path: IOPath, channel: FileChannel, writable: Boolean)
    extends FileHandleBase(path, writable):

  // The path may be renamed or unlinked while the file is open, so FileErrors.guard's look at the
  // path would misreport the cause
  private inline def guard[A](body: => A): A =
    try
      body
    catch
      case e: java.io.IOException =>
        throw IOOperationException(
          s"${path.path}: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}",
          FileErrorCode.Other,
          e
        )

  override protected def rawSize(): Long = guard(channel.size())

  override protected def rawWrite(
      position: Long,
      data: Array[Byte],
      offset: Int,
      length: Int
  ): Unit = guard {
    val buf = ByteBuffer.wrap(data, offset, length)
    var pos = position
    while buf.hasRemaining do
      pos += channel.write(buf, pos)
  }

  override protected def rawRead(
      position: Long,
      buffer: Array[Byte],
      offset: Int,
      length: Int
  ): Int = guard(channel.read(ByteBuffer.wrap(buffer, offset, length), position))

  override protected def rawTruncate(size: Long): Unit = guard {
    channel.truncate(size)
  }

  override protected def rawSync(metadata: Boolean): Unit = guard {
    channel.force(metadata)
  }

  override protected def rawClose(): Unit = guard(channel.close())

end NioFileHandle

private[io] object NioFileHandle:
  def open(path: IOPath, options: OpenOptions): FileHandle =
    val writable                       = options.mode != OpenMode.Read
    val openOptions: Array[OpenOption] =
      options.mode match
        case OpenMode.Read =>
          Array(READ)
        case OpenMode.ReadWrite =>
          Array(READ, WRITE, CREATE)
        case OpenMode.CreateNew =>
          Array(READ, WRITE, CREATE_NEW)
        case OpenMode.Truncate =>
          Array(READ, WRITE, CREATE, TRUNCATE_EXISTING)
    FileErrors.guard(path, forWrite = writable) {
      val nioPath = Paths.get(path.path)
      // Linux and macOS open a directory for reading without an error, and Windows reports any
      // open of one, CREATE_NEW included, as access denied
      if Files.isDirectory(nioPath) then
        if options.mode == OpenMode.CreateNew then
          throw FileAlreadyExistsException(s"Already exists: ${path.path}")
        else
          throw IOOperationException(s"Is a directory: ${path.path}", FileErrorCode.IsDirectory)
      if writable then
        NioDurableFiles.createParentDirectories(nioPath)
      NioFileHandle(path, FileChannel.open(nioPath, openOptions*), writable)
    }

end NioFileHandle
