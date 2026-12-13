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

import scala.scalajs.js.typedarray.Uint8Array

/** [[FileHandle]] over a Node.js file descriptor, with fs's synchronous calls */
private[io] class NodeFileHandle(path: IOPath, fd: Int, writable: Boolean)
    extends FileHandleBase(path, writable):

  override protected def rawSize(): Long = NodeErrors.wrap(NodeFSModule.fstatSync(fd).size.toLong)

  override protected def rawWrite(
      position: Long,
      data: Array[Byte],
      offset: Int,
      length: Int
  ): Unit =
    val buf = Uint8Array(length)
    var i   = 0
    while i < length do
      buf(i) = (data(offset + i) & 0xff).toShort
      i += 1
    NodeErrors.wrap {
      var written = 0
      while written < length do
        written +=
          NodeFSModule.writeSync(fd, buf, written, length - written, (position + written).toDouble)
    }

  override protected def rawRead(
      position: Long,
      buffer: Array[Byte],
      offset: Int,
      length: Int
  ): Int =
    val buf = Uint8Array(length)
    val n   = NodeErrors.wrap(NodeFSModule.readSync(fd, buf, 0, length, position.toDouble))
    var i   = 0
    while i < n do
      buffer(offset + i) = buf(i).toByte
      i += 1
    n

  override protected def rawTruncate(size: Long): Unit = NodeErrors.wrap(
    NodeFSModule.ftruncateSync(fd, size.toDouble)
  )

  // Node.js has no fallocate, and ftruncate alone gives a sparse file, so write zeros
  override protected def rawPreallocate(currentSize: Long, size: Long): Unit =
    val zeros    = Uint8Array(math.min(size - currentSize, 1L << 20).toInt)
    var position = currentSize
    NodeErrors.wrap {
      while position < size do
        val n = math.min(size - position, zeros.length.toLong).toInt
        position += NodeFSModule.writeSync(fd, zeros, 0, n, position.toDouble)
    }

  override protected def rawSync(metadata: Boolean): Unit = NodeErrors.wrap {
    if metadata then
      NodeFSModule.fsyncSync(fd)
    else
      NodeFSModule.fdatasyncSync(fd)
  }

  override protected def rawClose(): Unit = NodeErrors.wrap(NodeFSModule.closeSync(fd))

end NodeFileHandle

private[io] object NodeFileHandle:
  private val FileMode = 438 // 0o666, narrowed by the umask

  def open(path: IOPath, options: OpenOptions): FileHandle =
    val c                       = NodeFSModule.constants
    def flag(name: String): Int = c.selectDynamic(name).asInstanceOf[Int]
    val flags                   =
      options.mode match
        case OpenMode.Read =>
          flag("O_RDONLY")
        case OpenMode.ReadWrite =>
          flag("O_RDWR") | flag("O_CREAT")
        case OpenMode.CreateNew =>
          flag("O_RDWR") | flag("O_CREAT") | flag("O_EXCL")
        case OpenMode.Truncate =>
          flag("O_RDWR") | flag("O_CREAT") | flag("O_TRUNC")
    NodeErrors.wrap {
      val fd = NodeFSModule.openSync(path.path, flags, FileMode)
      // Linux and macOS open a directory for reading without an error
      def closeQuietly(): Unit =
        try
          NodeFSModule.closeSync(fd)
        catch
          case _: Throwable =>
            ()
      val isDirectory =
        try
          NodeFSModule.fstatSync(fd).isDirectory()
        catch
          case e: Throwable =>
            closeQuietly()
            throw e
      if isDirectory then
        closeQuietly()
        throw IOOperationException(s"EISDIR: ${path.path}", FileErrorCode.IsDirectory)
      NodeFileHandle(path, fd, options.mode != OpenMode.Read)
    }

  end open

end NodeFileHandle
