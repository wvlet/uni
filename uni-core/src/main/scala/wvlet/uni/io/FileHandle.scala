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

import java.io.EOFException

/**
  * How [[FileSystemBase.openFile]] opens a file.
  */
enum OpenMode:
  /** Read an existing file; writes fail */
  case Read

  /** Read and write, creating the file if it doesn't exist and keeping its content otherwise */
  case ReadWrite

  /** Read and write a new file; fail if it already exists */
  case CreateNew

  /** Read and write, creating the file or emptying an existing one */
  case Truncate

/**
  * Options for [[FileSystemBase.openFile]]. In the write modes, missing parent directories are
  * created.
  */
case class OpenOptions(
    /** How to open the file */
    mode: OpenMode = OpenMode.ReadWrite
):
  def withMode(value: OpenMode): OpenOptions = copy(mode = value)

object OpenOptions:
  val default: OpenOptions  = OpenOptions()
  val readOnly: OpenOptions = OpenOptions(mode = OpenMode.Read)

/**
  * An open file for positional reads and writes, appends, truncation, and forcing data to the
  * storage device. Opened with [[FileSystemBase.openFile]] on the JVM, Scala Native, and Node.js.
  *
  * A handle is not thread-safe. Use one writing handle per file, and don't let other handles or
  * processes write to the file while it is open: [[append]] keeps the end of the file in the handle
  * instead of asking the OS on each call.
  *
  * Failures throw the [[FileSystemBase]] exceptions: [[NoSuchFileException]],
  * [[FileAlreadyExistsException]], and [[IOOperationException]]; a call after [[close]] throws
  * [[IOOperationException]].
  */
trait FileHandle extends AutoCloseable:
  /** The path this handle was opened with */
  def path: IOPath

  /** The current file size in bytes */
  def size: Long

  /**
    * Writes `data(offset until offset + length)` at the end of the file. The handle reads the file
    * size once, on the first append, and then tracks the end itself: [[write]], [[truncate]], and
    * [[preallocate]] move it, and writes by other handles or processes don't.
    *
    * @return
    *   the file position the data was written at
    */
  def append(data: Array[Byte], offset: Int, length: Int): Long

  /** Writes all of `data` at the end of the file and returns the position it was written at. */
  def append(data: Array[Byte]): Long = append(data, 0, data.length)

  /**
    * Writes `data(offset until offset + length)` at `position`. Writing past the end grows the
    * file; a gap between the old end and `position` reads as zeros.
    */
  def write(position: Long, data: Array[Byte], offset: Int, length: Int): Unit

  /** Writes all of `data` at `position`. */
  def write(position: Long, data: Array[Byte]): Unit = write(position, data, 0, data.length)

  /**
    * Reads up to `length` bytes at `position` into `buffer(offset until offset + length)` without
    * moving any shared file position (pread).
    *
    * @return
    *   the number of bytes read, which is less than `length` only at the end of the file, and -1
    *   when `position` is at or beyond the end
    */
  def read(position: Long, buffer: Array[Byte], offset: Int, length: Int): Int

  /** Reads up to `length` bytes at `position`; the result is shorter at the end of the file. */
  def read(position: Long, length: Int): Array[Byte] =
    val buffer = new Array[Byte](length)
    var total  = 0
    var eof    = false
    while total < length && !eof do
      val n = read(position + total, buffer, total, length - total)
      if n <= 0 then
        eof = true
      else
        total += n
    if total == length then
      buffer
    else
      java.util.Arrays.copyOf(buffer, total)

  /**
    * Reads exactly `length` bytes at `position` into `buffer(offset until offset + length)`.
    *
    * @throws java.io.EOFException
    *   if the file ends first
    */
  def readFully(position: Long, buffer: Array[Byte], offset: Int, length: Int): Unit =
    var total = 0
    while total < length do
      val n = read(position + total, buffer, offset + total, length - total)
      if n <= 0 then
        throw EOFException(
          s"${path.path}: needed ${length} bytes at ${position}, but the file ends after ${total}"
        )
      total += n

  /**
    * Cuts the file to `size` bytes, e.g. to drop a torn record at the end of a log. A size at or
    * beyond the current size leaves the file unchanged.
    */
  def truncate(size: Long): Unit

  /**
    * Grows the file to at least `size` bytes and reserves storage blocks for the new region, which
    * reads as zeros. Existing bytes are unchanged, and a `size` at or below the current size does
    * nothing.
    *
    * Use it for logs that write records and call [[datasync]] per commit: a write that grows the
    * file makes fdatasync also commit the new size, so it costs as much as fsync, while writes
    * inside a preallocated region don't change the size. Call [[datasync]] once after it, so the
    * first commit doesn't flush the whole region.
    *
    * After preallocation the file size no longer marks the end of the data. Write records at an
    * offset you track with [[write]], and when you reopen the file, find the end of the valid data
    * with your own record framing or checksum, e.g. [[CRC32]]. [[append]] writes after the
    * preallocated region.
    *
    * Every platform writes zeros over the new region, `size` minus the current size bytes, once.
    * Calls that reserve blocks without writing them don't help: growing the size alone
    * (`setLength`, `ftruncate`) leaves a sparse file, and Linux `posix_fallocate` leaves unwritten
    * extents, so the first write to each block still makes fdatasync commit file-system metadata.
    *
    * @throws IOOperationException
    *   if the device runs out of space
    */
  def preallocate(size: Long): Unit

  /**
    * Forces the file's data and metadata to the storage device (fsync, or `FlushFileBuffers` on
    * Windows).
    */
  def sync(): Unit

  /**
    * Forces the file's data, and the metadata needed to read it back such as its size, to the
    * storage device (fdatasync). Falls back to [[sync]] where the OS has no fdatasync.
    *
    * It is cheaper than [[sync]] only when the writes since the last sync stayed inside the file
    * size; a write that grew the file makes it commit the new size too. For logs, see
    * [[preallocate]].
    */
  def datasync(): Unit

  /** Closes the handle. Closing again does nothing. */
  def close(): Unit

end FileHandle

/**
  * Argument checks and the closed and read-only states shared by the platform handles, which
  * implement only the raw calls.
  */
private[io] abstract class FileHandleBase(val path: IOPath, writable: Boolean) extends FileHandle:
  private var closed = false
  // The end of the file for append, or -1 until the first append reads the size
  private var end = -1L

  protected def rawSize(): Long
  protected def rawWrite(position: Long, data: Array[Byte], offset: Int, length: Int): Unit

  /** Reads at least one byte when `position` is before the end; returns -1 (or 0) at the end */
  protected def rawRead(position: Long, buffer: Array[Byte], offset: Int, length: Int): Int
  protected def rawTruncate(size: Long): Unit

  /** Writes zeros from `currentSize` to `size`; a platform may override it to reuse its buffer */
  protected def rawPreallocate(currentSize: Long, size: Long): Unit =
    val zeros    = new Array[Byte](math.min(size - currentSize, 1L << 20).toInt)
    var position = currentSize
    while position < size do
      val n = math.min(size - position, zeros.length.toLong).toInt
      rawWrite(position, zeros, 0, n)
      position += n

  protected def rawSync(metadata: Boolean): Unit
  protected def rawClose(): Unit

  private def checkOpen(): Unit =
    if closed then
      throw IOOperationException(s"${path.path}: the file handle is closed")

  private def checkWritable(): Unit =
    checkOpen()
    if !writable then
      throw IOOperationException(
        s"${path.path}: the file handle is open read-only",
        FileErrorCode.PermissionDenied
      )

  private def checkRange(array: Array[Byte], offset: Int, length: Int): Unit =
    if offset < 0 || length < 0 || offset > array.length - length then
      throw IndexOutOfBoundsException(
        s"offset ${offset} and length ${length} are out of an array of ${array.length}"
      )

  private def checkPosition(position: Long): Unit =
    if position < 0 then
      throw IllegalArgumentException(s"negative file position: ${position}")

  override def size: Long =
    checkOpen()
    rawSize()

  override def append(data: Array[Byte], offset: Int, length: Int): Long =
    checkWritable()
    checkRange(data, offset, length)
    val position =
      if end >= 0 then
        end
      else
        rawSize()
    end = -1 // A failed write may have written part of the data
    rawWrite(position, data, offset, length)
    end = position + length
    position

  override def write(position: Long, data: Array[Byte], offset: Int, length: Int): Unit =
    checkWritable()
    checkRange(data, offset, length)
    checkPosition(position)
    // Within the tracked end, or with no end tracked, a write leaves the tracked end correct
    if end >= 0 && length > 0 && position + length > end then
      end = -1
      rawWrite(position, data, offset, length)
      end = position + length
    else
      rawWrite(position, data, offset, length)

  override def read(position: Long, buffer: Array[Byte], offset: Int, length: Int): Int =
    checkOpen()
    checkRange(buffer, offset, length)
    checkPosition(position)
    if length == 0 then
      if position >= rawSize() then
        -1
      else
        0
    else
      val n = rawRead(position, buffer, offset, length)
      if n <= 0 then
        -1
      else
        n

  override def truncate(size: Long): Unit =
    checkWritable()
    if size < 0 then
      throw IllegalArgumentException(s"negative file size: ${size}")
    if size < rawSize() then
      end = -1
      rawTruncate(size)
      end = size

  override def preallocate(size: Long): Unit =
    checkWritable()
    if size < 0 then
      throw IllegalArgumentException(s"negative file size: ${size}")
    val currentSize = rawSize()
    if size > currentSize then
      end = -1
      rawPreallocate(currentSize, size)
      end = size

  // A read-only handle has nothing to flush, and Windows refuses FlushFileBuffers without write access
  override def sync(): Unit =
    checkOpen()
    if writable then
      rawSync(metadata = true)

  override def datasync(): Unit =
    checkOpen()
    if writable then
      rawSync(metadata = false)

  override def close(): Unit =
    if !closed then
      closed = true
      rawClose()

end FileHandleBase
