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
import java.io.InputStream
import scala.scalajs.js.typedarray.Uint8Array

/**
  * Reads a file through a Node.js file descriptor. It buffers, since each read of the descriptor is
  * a system call.
  *
  * @param isRegular
  *   true for a regular file, where a read fills the given array up to the end of the file. A read
  *   of a pipe or a terminal returns what has arrived, without waiting for more.
  */
private[io] class NodeFileInputStream(path: IOPath, fd: Int, isRegular: Boolean)
    extends InputStream:
  import NodeFileInputStream.*

  private val buffer = Uint8Array(BufferSize)
  private var pos    = 0
  private var limit  = 0
  private var closed = false
  // The bytes read from the descriptor so far
  private var consumed = 0L

  private def ensureOpen(): Unit =
    if closed then
      throw IOException(s"Stream closed: ${path}")

  /** Reads the next bytes into the empty buffer. False at the end of the file. */
  private def fill(): Boolean =
    pos = 0
    limit = 0
    // No position, so that pipes work too
    limit = NodeErrors.wrap(NodeFSModule.readSync(fd, buffer, 0, buffer.length, null))
    consumed += limit
    limit > 0

  override def read(): Int =
    ensureOpen()
    if pos < limit || fill() then
      val b = buffer(pos) & 0xff
      pos += 1
      b
    else
      -1

  override def read(b: Array[Byte], off: Int, len: Int): Int =
    if off < 0 || len < 0 || len > b.length - off then
      throw IndexOutOfBoundsException(s"offset=${off}, length=${len}, array size=${b.length}")
    ensureOpen()
    var n         = 0
    var continues = true
    while continues && n < len && (pos < limit || fill()) do
      val count = math.min(len - n, limit - pos)
      var i     = 0
      while i < count do
        b(off + n + i) = buffer(pos + i).toByte
        i += 1
      pos += count
      n += count
      continues = isRegular
    if n == 0 && len > 0 then
      -1
    else
      n

  /** The bytes left in a regular file, or the buffered ones of a pipe or a terminal */
  override def available(): Int =
    ensureOpen()
    val unread =
      if isRegular then
        math.max(0L, NodeErrors.wrap(NodeFSModule.fstatSync(fd)).size.toLong - consumed)
      else
        0L
    math.min(limit - pos + unread, Int.MaxValue.toLong).toInt

  override def close(): Unit =
    if !closed then
      closed = true
      NodeErrors.wrap(NodeFSModule.closeSync(fd))

end NodeFileInputStream

private[io] object NodeFileInputStream:
  private final val BufferSize = 64 * 1024

  def open(path: IOPath): NodeFileInputStream = NodeErrors.wrap {
    val fd = NodeFSModule.openSync(path.path, "r")
    try
      NodeFileInputStream(path, fd, NodeFSModule.fstatSync(fd).isFile())
    catch
      case e: Throwable =>
        NodeFSModule.closeSync(fd)
        throw e
  }
