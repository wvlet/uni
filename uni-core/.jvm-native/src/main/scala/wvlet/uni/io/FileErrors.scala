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

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
  * Maps the JVM's and Scala Native's file exceptions to uni's cross-platform ones.
  *
  * java.nio types map directly. A plain IOException (Scala Native's FileNotFoundException covers a
  * missing file, a directory, and a permission failure alike) is classified by looking at the path
  * after the failure.
  */
private[io] object FileErrors:

  /** Runs `body`, converting its IOExceptions to uni exceptions about `path`. */
  inline def guard[A](path: IOPath, forWrite: Boolean = false)(body: => A): A =
    try
      body
    catch
      case e: IOException =>
        throw toUni(e, path, forWrite)

  def toUni(e: IOException, path: IOPath, forWrite: Boolean): IOException =
    val message = Option(e.getMessage).filter(_.nonEmpty).getOrElse(path.path)
    def op(code: FileErrorCode): IOException = IOOperationException(message, code, e)
    e match
      case _: NoSuchFileException | _: FileAlreadyExistsException | _: IOOperationException =>
        e
      case _: java.nio.file.NoSuchFileException =>
        NoSuchFileException(message, e)
      case _: java.nio.file.FileAlreadyExistsException =>
        FileAlreadyExistsException(message, e)
      case _: java.nio.file.DirectoryNotEmptyException =>
        op(FileErrorCode.NotEmpty)
      case _: java.nio.file.NotDirectoryException =>
        op(FileErrorCode.NotDirectory)
      case _ =>
        val file = File(path.path)
        if !file.exists() then
          if hasFileAncestor(file) then
            op(FileErrorCode.NotDirectory)
          else if forWrite && parentNotWritable(file) then
            op(FileErrorCode.PermissionDenied)
          else
            NoSuchFileException(message, e)
        // Windows reports opening a directory as AccessDeniedException, so check this first
        else if file.isDirectory then
          op(FileErrorCode.IsDirectory)
        else if e.isInstanceOf[java.nio.file.AccessDeniedException] then
          op(FileErrorCode.PermissionDenied)
        else if (forWrite && !file.canWrite()) || (!forWrite && !file.canRead()) then
          op(FileErrorCode.PermissionDenied)
        else
          op(FileErrorCode.Other)
    end match

  end toUni

  /** True when some existing ancestor of `file` is not a directory (ENOTDIR). */
  def hasFileAncestor(file: File): Boolean =
    var parent = file.getAbsoluteFile.getParentFile
    var found  = false
    while parent != null && !found && !parent.isDirectory do
      if parent.exists() then
        found = true
      parent = parent.getParentFile
    found

  private def parentNotWritable(file: File): Boolean =
    val parent = file.getAbsoluteFile.getParentFile
    parent != null && parent.isDirectory && !parent.canWrite()

  /** An InputStream whose read failures are uni exceptions. */
  class GuardedInputStream(in: InputStream, path: IOPath) extends InputStream:
    override def read(): Int                                   = guard(path)(in.read())
    override def read(b: Array[Byte], off: Int, len: Int): Int = guard(path)(in.read(b, off, len))
    override def skip(n: Long): Long                           = guard(path)(in.skip(n))
    override def available(): Int                              = guard(path)(in.available())
    override def close(): Unit                                 = guard(path)(in.close())

  /** An OutputStream whose write failures are uni exceptions. */
  class GuardedOutputStream(out: OutputStream, path: IOPath) extends OutputStream:
    override def write(b: Int): Unit = guard(path, forWrite = true)(out.write(b))
    override def write(b: Array[Byte], off: Int, len: Int): Unit =
      guard(path, forWrite = true)(out.write(b, off, len))

    override def flush(): Unit = guard(path, forWrite = true)(out.flush())
    override def close(): Unit = guard(path, forWrite = true)(out.close())

end FileErrors
