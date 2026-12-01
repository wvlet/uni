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

import wvlet.uni.rx.Rx

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.scalajs.js
import scala.scalajs.js.typedarray.Int8Array
import scala.scalajs.js.typedarray.byteArray2Int8Array
import scala.scalajs.js.typedarray.int8Array2ByteArray

/**
  * A file of the origin private file system opened for synchronous access in a dedicated worker, by
  * [[Opfs.openSync]] or [[Opfs.openSyncForRead]].
  *
  * Writes change the file in place: if the worker stops midway, the file keeps what was written so
  * far. While the file is open, other [[Opfs]] reads and writes of it fail with
  * [[IOOperationException]], except that reads go on while it is open only for reading.
  */
final class OpfsFile private[io] (
    val path: IOPath,
    val isReadOnly: Boolean,
    handle: js.Dynamic,
    lock: Opfs.HeldLock
) extends AutoCloseable:
  private given ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.queue

  private var closed = false

  def size: Long = access(handle.getSize().asInstanceOf[Double].toLong)

  /** Reads `length` bytes starting at `offset` (fewer at the end of the file) */
  def read(offset: Long, length: Int): Array[Byte] =
    requireRange(offset, length)
    int8Array2ByteArray(
      readView(offset, math.max(0L, math.min(length.toLong, size - offset)).toInt)
    )

  /**
    * Reads up to `length` bytes starting at `offset` into `buf`, from index `bufOffset`. Returns
    * the number of bytes read, which is smaller than `length` only at the end of the file.
    */
  def readInto(offset: Long, buf: Array[Byte], bufOffset: Int, length: Int): Int =
    requireRange(offset, length)
    requireBuffer(buf, bufOffset, length)
    val bytes = int8Array2ByteArray(readView(offset, length))
    System.arraycopy(bytes, 0, buf, bufOffset, bytes.length)
    bytes.length

  /**
    * Writes `content` at `offset`, in place. Extends the file with zeros if it ends before `offset`
    */
  def write(offset: Long, content: Array[Byte]): Unit = write(offset, content, 0, content.length)

  /** Writes `length` bytes of `buf`, from index `bufOffset`, at `offset` of the file */
  def write(offset: Long, buf: Array[Byte], bufOffset: Int, length: Int): Unit =
    requireRange(offset, length)
    requireBuffer(buf, bufOffset, length)
    requireWritable()
    val bytes =
      if length == buf.length then
        buf
      else
        java.util.Arrays.copyOfRange(buf, bufOffset, bufOffset + length)
    val n = transfer(offset, byteArray2Int8Array(bytes))((view, at) => handle.write(view, at))
    if n < length then
      throw IOOperationException(s"Wrote only ${n} of ${length} bytes to ${path}")

  def append(content: Array[Byte]): Unit = write(size, content)

  /** Cuts the file to `newSize` bytes, or extends it with zeros */
  def truncate(newSize: Long): Unit =
    requireRange(newSize, 0)
    requireWritable()
    access {
      handle.truncate(newSize.toDouble)
    }

  /** Asks the browser to store the changes made so far */
  def flush(): Unit = access {
    if !isReadOnly then
      handle.flush()
  }

  /**
    * Closes the file. The file can be used again, here or elsewhere, only some time after this
    * returns; use [[closeAsync]] to wait for that.
    */
  override def close(): Unit =
    if !closed then
      closed = true
      try
        handle.close()
      catch
        case e: Throwable =>
          throw Opfs.translate(path, e)
      finally
        lock.release()

  /** Closes the file, and completes when other operations can use it again */
  def closeAsync: Rx[Unit] = Rx
    .single(())
    .flatMap { _ =>
      close()
      Rx.future(lock.released)
    }

  // byteArray2Int8Array copies, so a read can't go through it into the caller's array
  private def readView(offset: Long, length: Int): Int8Array =
    val view = Int8Array(length)
    val n    = transfer(offset, view)((v, at) => handle.read(v, at))
    if n == length then
      view
    else
      view.subarray(0, n)

  /** Runs `op` on the remaining part of `view` until it is done or `op` moves no more bytes */
  private def transfer(offset: Long, view: Int8Array)(op: (js.Any, js.Any) => js.Dynamic): Int =
    access {
      var pos      = 0
      var continue = true
      while continue && pos < view.length do
        val n =
          op(view.subarray(pos, view.length), js.Dynamic.literal(at = (offset + pos).toDouble))
            .asInstanceOf[Double]
            .toInt
        pos += n
        continue = n > 0
      pos
    }

  private def access[A](body: => A): A =
    if closed then
      throw IOOperationException(s"File is closed: ${path}")
    try
      body
    catch
      case e: js.JavaScriptException =>
        throw Opfs.translate(path, e)

  private def requireRange(offset: Long, length: Int): Unit =
    if offset < 0 || length < 0 then
      throw IllegalArgumentException(s"Invalid range: offset=${offset}, length=${length}")

  private def requireBuffer(buf: Array[Byte], bufOffset: Int, length: Int): Unit =
    if bufOffset < 0 || bufOffset > buf.length - length then
      throw IndexOutOfBoundsException(
        s"bufOffset=${bufOffset}, length=${length} is outside a buffer of ${buf.length} bytes"
      )

  private def requireWritable(): Unit =
    if isReadOnly then
      throw IOOperationException(s"File is open only for reading: ${path}")

end OpfsFile
