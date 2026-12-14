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

import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import scala.collection.mutable

/**
  * The file locks this process holds, shared by the JVM and Scala Native.
  *
  * A held path is checked here before any descriptor is opened on it: a POSIX record lock doesn't
  * conflict with a second lock from the same process, and closing any descriptor of the file drops
  * it.
  */
private[io] object FileLocks:
  // Absolute lock file paths (real parent folder + file name) held by this process
  private val held = mutable.Set.empty[String]

  /**
    * @param lockFile
    *   locks the file at the given absolute path, creating it; returns the release function, or
    *   None when another process holds the lock
    */
  def tryLock(path: IOPath)(lockFile: String => Option[() => Unit]): Option[FileLock] =
    val key   = lockKey(path)
    val added = synchronized(held.add(key))
    if !added then
      None
    else
      def forget(): Unit = synchronized(held -= key)
      val release        =
        try
          lockFile(key)
        catch
          case e: Throwable =>
            forget()
            throw e
      release match
        case None =>
          forget()
          None
        case Some(r) =>
          Some(
            FileLock(
              path,
              () =>
                try r()
                finally forget()
            )
          )

  private def lockKey(path: IOPath): String =
    FileErrors.guard(path, forWrite = true, opensFile = false) {
      val file   = Paths.get(path.path).toAbsolutePath.normalize
      val parent = file.getParent
      if parent == null then
        throw IOOperationException(
          s"Can't lock a root directory: ${path.path}",
          FileErrorCode.IsDirectory
        )
      NioDurableFiles.createParentDirectories(file)
      parent.toRealPath().resolve(file.getFileName).toString
    }

  /** Locks with java.nio, which returns null when another process holds the lock */
  def lockChannel(file: String): Option[() => Unit] =
    val path    = IOPath.parse(file)
    val channel =
      FileErrors.guard(path, forWrite = true) {
        FileChannel.open(Paths.get(file), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
      }
    val lock =
      try
        FileErrors.guard(path, forWrite = true)(channel.tryLock())
      catch
        // Another lock taken in this JVM through java.nio directly
        case _: OverlappingFileLockException =>
          null
        case e: Throwable =>
          channel.close()
          throw e
    if lock == null then
      channel.close()
      None
    else
      // Closing the channel releases its lock
      Some(() => channel.close())

end FileLocks
