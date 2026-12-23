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
package wvlet.uni.cloud.storage

import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath
import wvlet.uni.io.OpenOptions
import wvlet.uni.io.PermSet
import wvlet.uni.io.WriteMode
import wvlet.uni.io.WriteOptions
import wvlet.uni.log.LogSupport
import wvlet.uni.util.Sha256
import wvlet.uni.util.UUIDv4

import java.time.Instant
import scala.util.control.NonFatal

/**
  * The files of an [[ObjectCache]] with a directory. The name of a file has the SHA-256 of the
  * object URI, the part of the object it holds, and its size, so a later process finds it again and
  * notices when it was cut short. Files with other names are never read or deleted.
  */
private[storage] final class ObjectCacheDirectory(dir: IOPath) extends LogSupport:
  import ObjectCache.Part
  import ObjectCacheDirectory.*

  private var warned = false

  create()

  // The objects may be private, while the directory may be in a shared place such as /tmp
  private def create(): Unit =
    if !FileSystem.exists(dir) then
      FileSystem.createDirectory(dir)
      try
        FileSystem.setPermissions(dir, PermSet("rwx------"))
      catch
        case _: UnsupportedOperationException =>
          ()
        case NonFatal(e) =>
          warn(s"Can't limit the object cache in ${dir} to its owner: ${e.getMessage}")

  private def fileOf(id: String, part: Part, size: Long): IOPath =
    part match
      case Part.Range(offset, length) =>
        dir / s"${id}.${offset}-${length}.${size}.range"
      case _ =>
        dir / s"${id}.${size}.object"

  /**
    * The files left by an earlier cache, the oldest first. Its unfinished writes and the files that
    * were cut short are deleted
    */
  def open(): Seq[(String, Part, Long)] = FileSystem
    .listInfo(dir)
    .filter(_.isFile)
    .sortBy(_.lastModified.getOrElse(Instant.EPOCH))
    .flatMap { f =>
      val found: Option[(String, Part, String)] =
        f.path.fileName match
          case ObjectName(id, size) =>
            Some((id, Part.Whole, size))
          case RangeName(id, offset, length, size) =>
            for
              o <- offset.toLongOption
              n <- length.toLongOption
            yield (id, Part.Range(o, n), size)
          case TempName() =>
            discard(f.path)
            None
          case _ =>
            None
      found.flatMap { (id, part, size) =>
        if size == f.size.toString then
          Some((id, part, f.size))
        else
          discard(f.path)
          None
      }
    }

  /**
    * Writes the bytes to a temporary file, or returns None when that fails. They are flushed to the
    * device before [[publish]] gives the file its name, so a crash leaves no damaged file
    */
  def write(id: String, bytes: Array[Byte]): Option[IOPath] =
    val temp = dir / s"${id}.${UUIDv4.newUUID()}.tmp"
    try
      create()
      FileSystem.writeBytes(temp, bytes, WriteOptions(WriteMode.CreateNew, sync = true))
      Some(temp)
    catch
      case NonFatal(e) =>
        warnOnce(e)
        discard(temp)
        None

  def publish(temp: IOPath, id: String, part: Part, size: Long): Boolean =
    try
      FileSystem.atomicReplace(temp, fileOf(id, part, size))
      true
    catch
      case NonFatal(e) =>
        warnOnce(e)
        discard(temp)
        false

  def discard(file: IOPath): Unit =
    try
      FileSystem.deleteIfExists(file)
    catch
      case NonFatal(e) =>
        debug(s"Can't delete ${file} of the object cache", e)

  def delete(id: String, part: Part, size: Long): Unit = discard(fileOf(id, part, size))

  /** `length` bytes from `offset` of the file of `size` bytes, or None when they can't be read */
  def read(id: String, part: Part, size: Long, offset: Long, length: Int): Option[Array[Byte]] =
    try
      val file  = FileSystem.openFile(fileOf(id, part, size), OpenOptions.readOnly)
      val bytes =
        try file.read(offset, length)
        finally file.close()
      Option.when(bytes.length == length)(bytes)
    catch
      case NonFatal(e) =>
        debug(s"Can't read a cached object from ${dir}", e)
        None

  // A full disk would log one line for each object
  private def warnOnce(e: Throwable): Unit =
    if !warned then
      warned = true
      warn(s"Can't write to the object cache in ${dir}: ${e.getMessage}")

end ObjectCacheDirectory

private[storage] object ObjectCacheDirectory:
  private val ObjectName = "([0-9a-f]{64})\\.([0-9]+)\\.object".r
  private val RangeName  = "([0-9a-f]{64})\\.([0-9]+)-([0-9]+)\\.([0-9]+)\\.range".r
  private val TempName   = "[0-9a-f]{64}\\.[0-9a-f-]{36}\\.tmp".r

  def idOf(uri: ObjectUri): String = Sha256.hex(uri.toString)
