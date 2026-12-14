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

import scala.scalanative.libc.errno.errno
import scala.scalanative.libc.stdio
import scala.scalanative.libc.string.strerror
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.posix.errno.EACCES
import scala.scalanative.posix.errno.EAGAIN
import scala.scalanative.posix.fcntl
import scala.scalanative.posix.fcntlOps.*
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*
import scala.scalanative.windows.ErrorCodes.ERROR_LOCK_VIOLATION
import scala.scalanative.windows.ErrorHandlingApi.GetLastError
import scala.scalanative.windows.FileApi.*
import scala.scalanative.windows.FileApiExt.*
import scala.scalanative.windows.HandleApi.CloseHandle
import scala.scalanative.windows.HandleApiExt.INVALID_HANDLE_VALUE
import scala.scalanative.windows.MinWinBaseApi.OVERLAPPED
import scala.scalanative.windows.winnt.AccessRights.FILE_GENERIC_WRITE

/**
  * Scala Native file locks. javalib's `FileChannel.tryLock` can't be used: on POSIX it throws the
  * same IOException for a held lock and for a real error, and on Windows it waits for the lock.
  */
private[io] object NativeFileLock:

  def lock(file: String): Option[() => Unit] =
    if LinktimeInfo.isWindows then
      lockWindows(file)
    else
      lockPosix(file)

  private def openError(file: String, detail: String): java.io.IOException = FileErrors.toUni(
    java.io.IOException(s"Can't open the lock file ${file}: ${detail}"),
    IOPath.parse(file),
    forWrite = true
  )

  // fcntl, not flock: the JVM's FileChannel locks use fcntl, so a JVM process and a native process
  // exclude each other only when both use it (Linux keeps flock and fcntl locks apart)
  private def lockPosix(file: String): Option[() => Unit] =
    val fd = Zone {
      fcntl.open(
        toCString(file),
        fcntl.O_RDWR | fcntl.O_CREAT | fcntl.O_CLOEXEC,
        420.toUInt
      ) // 0644
    }
    if fd < 0 then
      throw openError(file, fromCString(strerror(errno)))
    val fl = stackalloc[fcntl.flock]()
    fl.l_start = 0.toSize
    fl.l_len = 0.toSize // to the end of the file, however it grows
    fl.l_pid = 0
    fl.l_type = fcntl.F_WRLCK
    fl.l_whence = stdio.SEEK_SET
    if fcntl.fcntl(fd, fcntl.F_SETLK, fl) == 0 then
      Some(() => unistd.close(fd))
    else
      val err = errno
      unistd.close(fd)
      if err == EAGAIN || err == EACCES then
        None
      else
        throw IOOperationException(s"Can't lock ${file}: ${fromCString(strerror(err))}")

  private def lockWindows(file: String): Option[() => Unit] =
    val handle = Zone {
      CreateFileW(
        toCWideStringUTF16LE(file),
        desiredAccess = FILE_GENERIC_WRITE,
        shareMode = FILE_SHARE_READ | FILE_SHARE_WRITE,
        securityAttributes = null,
        creationDisposition = OPEN_ALWAYS,
        flagsAndAttributes = FILE_ATTRIBUTE_NORMAL,
        templateFile = null
      )
    }
    if handle == INVALID_HANDLE_VALUE then
      throw openError(file, s"error ${GetLastError()}")
    val overlapped = stackalloc[OVERLAPPED]() // zeroed: the range starts at offset 0
    val all        = 0xffffffff.toUInt
    val locked     = LockFileEx(
      handle,
      LOCKFILE_EXCLUSIVE_LOCK | LOCKFILE_FAIL_IMMEDIATELY,
      0.toUInt,
      all,
      all,
      overlapped
    )
    if locked then
      Some(() => CloseHandle(handle))
    else
      val err = GetLastError()
      CloseHandle(handle)
      if err == ERROR_LOCK_VIOLATION then
        None
      else
        throw IOOperationException(s"Can't lock ${file}: error ${err}")

  end lockWindows

end NativeFileLock
