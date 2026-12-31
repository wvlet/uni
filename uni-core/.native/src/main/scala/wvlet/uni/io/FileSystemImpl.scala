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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.collection.mutable.ArrayBuffer
import scala.scalanative.meta.LinktimeInfo
import scalanative.posix.grp
import scalanative.posix.pwd
import scalanative.posix.pwdOps.*
import scalanative.posix.sys.stat as statMod
import scalanative.posix.sys.statOps.*
import scalanative.posix.unistd
import scalanative.unsafe.*
import scalanative.unsigned.*
import scalanative.windows.{CWString, WChar}
import scalanative.windows.ErrorCodes.*
import scalanative.windows.ErrorHandlingApi.GetLastError
import scalanative.windows.FileApi.*
import scalanative.windows.FileApiExt.*
import scalanative.windows.FileApiOps.*
import scalanative.windows.HandleApi.CloseHandle
import scalanative.windows.HandleApiExt.INVALID_HANDLE_VALUE
import scalanative.windows.MinWinBaseApiOps.FileTimeOps

/**
  * Scala Native implementation of FileSystem. Uses java.io APIs which are well-supported in Scala
  * Native.
  */
private[io] object FileSystemNative extends FileSystemBase:
  // Initialize platform settings
  IOPath.separator = File.separator
  IOPath.isWindows = System.getProperty("os.name", "").toLowerCase.contains("win")

  private given ExecutionContext = ExecutionContext.global

  private def toJavaFile(path: IOPath): File = File(path.path)

  // On Windows, Scala Native's File.list throws (instead of returning null) when the folder
  // vanishes between its existence check and the security-descriptor lookup
  private def listFilesOrEmpty(dir: File): Array[File] =
    try
      Option(dir.listFiles()).getOrElse(Array.empty[File])
    catch
      case _: IOException if !dir.exists() =>
        Array.empty[File]

  override def currentDirectory: IOPath = IOPath.parse(System.getProperty("user.dir", "."))

  override def homeDirectory: IOPath = IOPath.parse(System.getProperty("user.home", "."))

  override def tempDirectory: IOPath = IOPath.parse(System.getProperty("java.io.tmpdir", "/tmp"))

  override def isBrowser: Boolean = false
  override def isNode: Boolean    = false

  override def exists(path: IOPath): Boolean = toJavaFile(path).exists()

  override def isFile(path: IOPath): Boolean = toJavaFile(path).isFile

  override def isDirectory(path: IOPath): Boolean = toJavaFile(path).isDirectory

  override def info(path: IOPath): FileInfo =
    if LinktimeInfo.isWindows then
      windowsInfo(path)
    else
      Zone {
        val buf = stackalloc[statMod.stat]()
        if statMod.lstat(toCString(path.path), buf) != 0 then
          FileInfo.notFound(path)
        else
          val file                   = toJavaFile(path)
          val (fileOwner, fileGroup) = ownerAndGroup(buf)
          val isLink                 = statMod.S_ISLNK(buf.st_mode) != 0
          FileInfo(
            path = path,
            fileType = posixFileType(buf),
            // The link itself has no size or time here; listInfo reports those of the link
            size =
              if isLink then
                0L
              else
                buf.st_size.toLong
            ,
            lastModified =
              if isLink then
                None
              else
                Some(Instant.ofEpochSecond(buf.st_mtim._1.toLong, buf.st_mtim._2.toLong))
            ,
            isReadable = file.canRead,
            isWritable = file.canWrite,
            isExecutable = file.canExecute,
            isHidden = path.fileName.startsWith("."),
            permissions = Some(PermSet(buf.st_mode.toInt & PermSet.PermissionMask)),
            owner = fileOwner,
            group = fileGroup
          )
        end if
      }

  end info

  private def posixFileType(buf: Ptr[statMod.stat]): FileType =
    val mode = buf.st_mode
    if statMod.S_ISLNK(mode) != 0 then
      FileType.SymbolicLink
    else if statMod.S_ISREG(mode) != 0 then
      FileType.File
    else if statMod.S_ISDIR(mode) != 0 then
      FileType.Directory
    else
      FileType.Other

  private def mtimeMillis(buf: Ptr[statMod.stat]): Long =
    val t = buf.st_mtim
    t._1.toLong * 1000L + t._2.toLong / 1000000L

  private def ownerAndGroup(buf: Ptr[statMod.stat]): (Option[String], Option[String]) =
    val ownerName =
      val pwBuf = stackalloc[pwd.passwd]()
      if pwd.getpwuid(buf.st_uid, pwBuf) == 0 then
        Some(fromCString(pwBuf.pw_name))
      else
        None
    val groupName =
      val grBuf = stackalloc[grp.group]()
      if grp.getgrgid(buf.st_gid, grBuf) == 0 then
        Some(fromCString(grBuf._1)) // _1 is gr_name
      else
        None
    (ownerName, groupName)

  // MSVC's CRT has no lstat, getpwuid, or getgrgid
  private def windowsInfo(path: IOPath): FileInfo =
    val file = toJavaFile(path)
    if !file.exists() then
      FileInfo.notFound(path)
    else
      val fileType = windowsFileType(file)
      FileInfo(
        path = path,
        fileType = fileType,
        size = windowsSize(file, fileType),
        lastModified = Some(Instant.ofEpochMilli(file.lastModified())),
        isReadable = file.canRead,
        isWritable = file.canWrite,
        isExecutable = file.canExecute,
        isHidden = file.isHidden
      )

  // Links and other reparse points first, as on the JVM: a junction also has the directory
  // attribute, and must not pass as a plain directory
  private def windowsFileType(file: File): FileType = Zone {
    val path       = windowsApiPath(file)
    val attributes = GetFileAttributesW(path)
    if attributes == INVALID_FILE_ATTRIBUTES then
      FileType.NotFound
    else
      windowsFileType(path, attributes)
  }

  private def windowsFileType(path: CWString, attributes: UInt): FileType =
    def has(attribute: UInt): Boolean = (attributes & attribute) != 0.toUInt

    if has(FILE_ATTRIBUTE_REPARSE_POINT) then
      if reparseTag(path).contains(IO_REPARSE_TAG_SYMLINK) then
        FileType.SymbolicLink
      else
        FileType.Other
    else if has(FILE_ATTRIBUTE_DIRECTORY) then
      FileType.Directory
    else
      FileType.File

  end windowsFileType

  // File.length follows a link; the link itself has no size
  private def windowsSize(file: File, fileType: FileType): Long =
    if fileType == FileType.SymbolicLink then
      0L
    else
      file.length()

  // The Windows API needs a prefix for paths near MAX_PATH (260), as java.io.File adds. Not through
  // java.nio.file.Path, which rejects some names that exist on disk
  private def windowsApiPath(file: File)(using Zone): CWString =
    val path = toCWideStringUTF16LE(file.getAbsolutePath)
    if file.getAbsolutePath.length < 248 then
      path
    else
      val capacity = GetFullPathNameW(path, 0.toUInt, null, null)
      val buffer   = alloc[WChar](capacity.toInt + 1)
      GetFullPathNameW(path, capacity, buffer, null)
      val fullPath = fromCWideString(buffer, StandardCharsets.UTF_16LE)
      toCWideStringUTF16LE(
        if fullPath.startsWith("\\\\?\\") || fullPath.startsWith("\\\\.\\") then
          fullPath
        else if fullPath.startsWith("\\\\") then
          s"\\\\?\\UNC\\${fullPath.substring(2)}"
        else
          s"\\\\?\\${fullPath}"
      )

  private def reparseTag(path: CWString): Option[UInt] =
    val data   = stackalloc[Win32FindDataW]()
    val handle = FindFirstFileW(path, data)
    if handle == INVALID_HANDLE_VALUE then
      None
    else
      FindClose(handle)
      Some(data.reserved0)

  override def readString(path: IOPath): String =
    new String(readBytes(path), StandardCharsets.UTF_8)

  override def readBytes(path: IOPath): Array[Byte] =
    val fis = readStream(path)
    try
      // Room for one more byte than the file has, so that the end is seen without growing. A file
      // such as /proc/self/status reports no size, and one that is written to may grow
      val size   = toJavaFile(path).length().min(Int.MaxValue - 9L).toInt
      var buffer = Array.ofDim[Byte]((size + 1).max(512))
      var length = 0
      var read   = 0
      while {
        read = fis.read(buffer, length, buffer.length - length)
        read != -1
      } do
        length += read
        if length == buffer.length then
          buffer = java.util.Arrays.copyOf(buffer, (length * 2L).min(Int.MaxValue - 8L).toInt)
      java.util.Arrays.copyOf(buffer, length)
    finally
      fis.close()

  override def readLines(path: IOPath): Seq[String] = readString(path).split("\n").toSeq

  override def readChunks(path: IOPath, chunkSize: Int): Iterator[Array[Byte]] =
    val in = readStream(path)
    // The first chunk is read eagerly, so a failure there must close the stream
    try
      CloseableChunkIterator(in, chunkSize)
    catch
      case e: Throwable =>
        in.close()
        throw e

  override def readStream(path: IOPath): InputStream =
    val in = FileErrors.guard(path)(FileInputStream(toJavaFile(path)))
    FileErrors.GuardedInputStream(in, path)

  private def createParentDirectories(path: IOPath): Unit =
    val parent = toJavaFile(path).getAbsoluteFile.getParentFile
    if parent != null && !parent.exists() then
      createDirectory(IOPath.parse(parent.getPath))

  private def openOutput(path: IOPath, mode: WriteMode): OutputStream =
    createParentDirectories(path)
    val file = toJavaFile(path)
    val out  =
      FileErrors.guard(path, forWrite = true) {
        mode match
          case WriteMode.CreateNew =>
            // createNewFile() is an atomic check-and-create
            if !file.createNewFile() then
              throw FileAlreadyExistsException(path.path)
            FileOutputStream(file, false)
          case WriteMode.Create =>
            FileOutputStream(file, false)
          case WriteMode.Append =>
            FileOutputStream(file, true)
      }
    FileErrors.GuardedOutputStream(out, path)

  override def writeStream(path: IOPath, mode: WriteMode): OutputStream = openOutput(path, mode)

  override def writeString(path: IOPath, content: String, mode: WriteMode): Unit = writeBytes(
    path,
    content.getBytes(StandardCharsets.UTF_8),
    mode
  )

  override def writeBytes(path: IOPath, content: Array[Byte], mode: WriteMode): Unit =
    val out = openOutput(path, mode)
    try out.write(content)
    finally out.close()

  // File.listFiles turns a file of `D:`, the current folder on drive D, into `D:\file`.
  // IOPath.resolve would read a file name such as `a:b` as a path on a drive
  private def childPaths(dir: IOPath): Seq[IOPath] = listFilesOrEmpty(toJavaFile(dir))
    .toSeq
    .map(f => childPath(dir, f.getName))

  private def childPath(dir: IOPath, name: String): IOPath = IOPath(
    dir.segments :+ name,
    dir.isAbsolute
  )

  override def list(path: IOPath, options: ListOptions): Seq[IOPath] =
    val dir = toJavaFile(path)
    if !dir.isDirectory then
      Seq.empty
    else
      val maxDepth =
        if options.recursive then
          options.maxDepth.getOrElse(Int.MaxValue)
        else
          1

      def listRecursive(currentDir: IOPath, currentDepth: Int): Seq[IOPath] =
        if currentDepth > maxDepth then
          Seq.empty
        else
          val children = childPaths(currentDir)
          var result   = children

          // Filter hidden files
          if !options.includeHidden then
            result = result.filterNot(p => toJavaFile(p).isHidden || p.fileName.startsWith("."))

          // Recurse into subdirectories
          if options.recursive && currentDepth < maxDepth then
            val subdirs = children.filter(p => isDirectoryNoFollow(toJavaFile(p)))
            result = result ++ subdirs.flatMap(subdir => listRecursive(subdir, currentDepth + 1))

          result

      var result = listRecursive(path, 1)

      // Filter by extension (exclude directories when filtering by extension)
      if options.extensions.nonEmpty then
        val exts = options.extensions.map(_.toLowerCase).toSet
        result = result.filter { p =>
          val ext = p.extension.toLowerCase
          ext.nonEmpty && exts.contains(ext)
        }

      // Filter by glob pattern
      options
        .glob
        .foreach { pattern =>
          val regex = ListOptions.globToRegex(pattern)
          result = result.filter { p =>
            regex.matches(p.path) || regex.matches(p.fileName)
          }
        }

      result

    end if

  end list

  override def listInfo(path: IOPath): Seq[FileInfo] =
    val entries =
      if LinktimeInfo.isWindows then
        windowsNames(path).flatMap(name => windowsListedInfo(childPath(path, name)))
      else
        posixListInfo(path)
    entries.sortBy(_.fileName)

  // Not File.list, which first checks the access rights of the folder, a slow call on Windows
  private def windowsNames(dir: IOPath): Seq[String] = Zone {
    val pattern = windowsApiPath(File(s"${toJavaFile(dir).getAbsolutePath}\\*"))
    val data    = stackalloc[Win32FindDataW]()
    val handle  = FindFirstFileW(pattern, data)
    if handle == INVALID_HANDLE_VALUE then
      val err     = GetLastError()
      val missing =
        err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND || err == ERROR_DIRECTORY
      // A folder that is being deleted denies access, and has no attributes
      if missing || !toJavaFile(dir).isDirectory then
        Seq.empty
      else
        throw windowsListError(dir, err)
    else
      try
        val names = Seq.newBuilder[String]
        var found = true
        while found do
          val name = fromCWideString(data.fileName, StandardCharsets.UTF_16LE)
          if name != "." && name != ".." then
            names += name
          found = FindNextFileW(handle, data)
        val err = GetLastError()
        if err != ERROR_NO_MORE_FILES then
          throw windowsListError(dir, err)
        names.result()
      finally
        FindClose(handle)
  }

  private def windowsListError(dir: IOPath, err: UInt): IOOperationException = IOOperationException(
    s"Failed to list: ${dir.path} (error ${err})",
    if err == ERROR_ACCESS_DENIED then
      FileErrorCode.PermissionDenied
    else
      FileErrorCode.Other
  )

  // Not from the data of FindNextFileW, whose size and time are stale for a file that is open or
  // was changed through another hard link. None for a file deleted after the listing
  private def windowsListedInfo(path: IOPath): Option[FileInfo] = Zone {
    val apiPath = windowsApiPath(toJavaFile(path))
    val data    = stackalloc[Win32FileAttributeData]()
    if !GetFileAttributesExW(apiPath, GetFileExInfoStandard, data) then
      None
    else
      val fileType = windowsFileType(apiPath, data.fileAttributes)
      val size     =
        if fileType == FileType.SymbolicLink || fileType == FileType.Directory then
          0L
        else
          (data._5.toLong << 32) | data._6.toLong
      Some(
        FileInfo.listed(
          path,
          fileType,
          size,
          FileTimeOps.toUnixEpochMillis(data.lastWriteTime),
          None
        )
      )
  }

  private def posixListInfo(path: IOPath): Seq[FileInfo] =
    import scalanative.posix.dirent
    import scalanative.posix.direntOps.*
    import scalanative.posix.errno.{ENOENT, ENOTDIR}
    val names = ArrayBuffer.empty[String]
    Zone {
      val dir = dirent.opendir(toCString(path.path))
      if dir == null then
        val err = scalanative.libc.errno.errno
        if err != ENOENT && err != ENOTDIR then
          throw errnoError(s"Failed to list: ${path.path}", err)
      else
        try
          var entry = dirent.readdir(dir)
          while entry != null do
            val name = fromCString(entry.d_name)
            if name != "." && name != ".." then
              names += name
            entry = dirent.readdir(dir)
        finally
          dirent.closedir(dir)
    }
    val result = ArrayBuffer.empty[FileInfo]
    val buf    = stackalloc[statMod.stat]()
    names.foreach { name =>
      val child = childPath(path, name)
      // errno is read before the Zone frees its memory
      val err = Zone {
        if statMod.lstat(toCString(child.path), buf) == 0 then
          0
        else
          scalanative.libc.errno.errno
      }
      if err == 0 then
        result +=
          FileInfo.listed(
            child,
            posixFileType(buf),
            buf.st_size.toLong,
            mtimeMillis(buf),
            Some(PermSet(buf.st_mode.toInt & PermSet.PermissionMask))
          )
      // An entry deleted after the directory read is left out
      else if err != ENOENT then
        throw errnoError(s"Failed to stat: ${child.path}", err)
    }
    result.toSeq

  end posixListInfo

  // Not File.mkdirs(), which returns false when another thread creates one of the parents first
  private def makeDirectories(file: java.io.File): Boolean =
    def makeInParent: Boolean =
      val parent = file.getParentFile
      parent != null && makeDirectories(parent) && file.mkdir()
    file.isDirectory || file.mkdir() || makeInParent || file.isDirectory

  override def createDirectory(path: IOPath): Unit =
    val file = toJavaFile(path)
    if !makeDirectories(file) then
      if file.exists() then
        throw FileAlreadyExistsException(s"Not a directory: ${path.path}")
      throw FileErrors.toUni(
        java.io.IOException(s"Failed to create directory: ${path.path}"),
        path,
        forWrite = true
      )

  override def delete(path: IOPath): Boolean =
    val file = toJavaFile(path)
    if !file.exists() then
      false
    else
      deleteFile(file)
      true

  /** Deletes one file or empty folder, throwing why when it fails; a vanished path is no error. */
  private def deleteFile(file: File): Unit =
    if !file.delete() && existsNoFollow(file) then
      val path    = IOPath.parse(file.getPath)
      val message = s"Failed to delete: ${file.getPath}"
      if file.isDirectory && listFilesOrEmpty(file).nonEmpty then
        throw IOOperationException(s"Directory not empty: ${file.getPath}", FileErrorCode.NotEmpty)
      val parent = file.getAbsoluteFile.getParentFile
      if parent != null && !parent.canWrite() then
        throw IOOperationException(message, FileErrorCode.PermissionDenied)
      throw FileErrors.toUni(java.io.IOException(message), path, forWrite = true, opensFile = false)

  override def deleteRecursively(path: IOPath): Boolean =
    val file = toJavaFile(path)
    if !file.exists() then
      false
    else
      deleteRecursivelyInternal(file)
      true

  // File.isDirectory would follow a link and delete the files of the linked folder
  private def deleteRecursivelyInternal(file: File): Unit =
    if isDirectoryNoFollow(file) then
      listFilesOrEmpty(file).foreach(deleteRecursivelyInternal)
    deleteFile(file)

  private[io] def isDirectoryNoFollow(file: File): Boolean =
    fileTypeNoFollow(file) == FileType.Directory

  private def isSymbolicLink(file: File): Boolean = fileTypeNoFollow(file) == FileType.SymbolicLink

  /** Unlike File.exists, true for a link to nothing */
  private def existsNoFollow(file: File): Boolean = fileTypeNoFollow(file) != FileType.NotFound

  private def fileTypeNoFollow(file: File): FileType =
    if LinktimeInfo.isWindows then
      windowsFileType(file)
    else
      Zone {
        val buf = stackalloc[statMod.stat]()
        if statMod.lstat(toCString(file.getPath), buf) == 0 then
          posixFileType(buf)
        else
          FileType.NotFound
      }

  override def copy(source: IOPath, target: IOPath, options: CopyOptions): Unit = copyFiles(
    source,
    target,
    options,
    deletesSource = false
  )

  private def copyFiles(
      source: IOPath,
      target: IOPath,
      options: CopyOptions,
      deletesSource: Boolean
  ): Unit =
    val sourceFile = toJavaFile(source)
    val targetFile = toJavaFile(target)

    if !sourceFile.exists() then
      throw NoSuchFileException(s"Source not found: ${source}")

    createParentDirectories(target)

    if sourceFile.isDirectory && options.recursive then
      createDirectory(target)
      val guard = CopyGuard(
        source,
        target,
        sourceFile.getCanonicalPath,
        targetFile.getCanonicalPath
      )

      // Deleting a link to a folder keeps the files of the folder
      val deletesFolder = deletesSource && isDirectoryNoFollow(sourceFile)

      def copyFolder(from: File, to: File, entered: List[String]): Unit =
        val real = from.getCanonicalPath
        guard.checkFolder(from.getPath, real, entered)
        createDirectory(IOPath.parse(to.getPath))
        if deletesFolder then
          guard.checkMoveTarget(to.getPath, to.getCanonicalPath)
        listFilesOrEmpty(from).foreach { file =>
          val targetChild = File(to, file.getName)
          if file.isDirectory then
            copyFolder(file, targetChild, real :: entered)
          else
            if !options.overwrite && existsNoFollow(targetChild) then
              throw FileAlreadyExistsException(targetChild.getPath)
            // checkMoveTarget covers moves: a file met again here is outside of the source
            copyFile(file, targetChild, deletesSource = false, isMove = deletesSource)
        }

      copyFolder(sourceFile, targetFile, Nil)
    else
      if !options.overwrite && existsNoFollow(targetFile) then
        throw FileAlreadyExistsException(target.path)
      copyFile(sourceFile, targetFile, deletesSource, isMove = deletesSource)
    end if

  end copyFiles

  private def copyFile(source: File, target: File, deletesSource: Boolean, isMove: Boolean): Unit =
    val in = readStream(IOPath.parse(source.getPath))
    try
      val buffer = new Array[Byte](8192)
      // Before the target changes: a folder opens like a file, and fails only here
      val firstRead = in.read(buffer)

      def writeAll(mode: WriteMode): Unit =
        val out = openOutput(IOPath.parse(target.getPath), mode)
        try
          var read = firstRead
          while read != -1 do
            out.write(buffer, 0, read)
            read = in.read(buffer)
        finally
          out.close()

      val sameFile = isSameFile(source, target)
      if sameFile && isSameEntry(source, target) then
        if deletesSource then
          throw IOOperationException(
            s"Can't move ${source.getPath} to ${target.getPath}: both are the same file"
          )
      else if isSymbolicLink(target) || (isMove && !sameFile && hasHardLinks(target)) then
        // Opening the target would write to the file that a symbolic link points to, or to another
        // file of the source, which the move deletes
        deleteFile(target)
        writeAll(WriteMode.CreateNew)
      // Opening a hard link of the source would empty both
      else if !sameFile then
        writeAll(WriteMode.Create)
    finally
      in.close()
    end try

  end copyFile

  /** Whether two paths lead to one file, through links, junctions, or hard links. */
  private def isSameFile(a: File, b: File): Boolean =
    val id = fileStat(b).map(_.id)
    id.isDefined && id == fileStat(a).map(_.id)

  private def hasHardLinks(file: File): Boolean =
    // A folder also has several links
    file.isFile && fileStat(file).exists(_.links > 1)

  /**
    * Whether two paths of one file name the same folder entry, so that deleting one deletes both.
    * Hard links, and a link and its target, are separate entries.
    */
  private def isSameEntry(a: File, b: File): Boolean =
    def folder(file: File): String = File(file.getAbsoluteFile.getParent).getCanonicalPath
    a.getName.equalsIgnoreCase(b.getName) && folder(a) == folder(b) &&
    isSymbolicLink(a) == isSymbolicLink(b)

  /** The volume and the number of a file, and how many names it has */
  private case class FileStat(id: (Long, Long), links: Long)

  /** Describes the file that a path leads to. */
  private def fileStat(file: File): Option[FileStat] =
    if LinktimeInfo.isWindows then
      windowsFileStat(file)
    else
      Zone {
        val buf = stackalloc[statMod.stat]()
        if statMod.stat(toCString(file.getPath), buf) == 0 then
          Some(FileStat((buf.st_dev.toLong, buf.st_ino.toLong), buf.st_nlink.toLong))
        else
          None
      }

  private def windowsFileStat(file: File): Option[FileStat] = Zone {
    val handle = CreateFileW(
      windowsApiPath(file),
      desiredAccess = 0.toUInt,
      shareMode = FILE_SHARE_ALL,
      securityAttributes = null,
      creationDisposition = OPEN_EXISTING,
      flagsAndAttributes = FILE_FLAG_BACKUP_SEMANTICS,
      templateFile = null
    )
    if handle == INVALID_HANDLE_VALUE then
      None
    else
      try
        val data = stackalloc[ByHandleFileInformation]()
        if GetFileInformationByHandle(handle, data) then
          Some(
            FileStat(
              (data.volumeSerialNumber.toLong, data.fileIndex.toLong),
              data.numberOfLinks.toLong
            )
          )
        else
          None
      finally
        CloseHandle(handle)
  }

  override def move(source: IOPath, target: IOPath, overwrite: Boolean): Unit =
    val sourceFile = toJavaFile(source)
    val targetFile = toJavaFile(target)

    if !sourceFile.exists() then
      throw NoSuchFileException(s"Source not found: ${source}")
    if !overwrite && existsNoFollow(targetFile) then
      throw FileAlreadyExistsException(target.path)

    createParentDirectories(target)

    // Try rename first (atomic on same filesystem)
    if !sourceFile.renameTo(targetFile) then
      // Fallback to copy + delete
      copyFiles(
        source,
        target,
        CopyOptions(overwrite = overwrite, recursive = true),
        deletesSource = true
      )
      deleteRecursively(source)

  override def writeStream(path: IOPath, options: WriteOptions): OutputStream =
    if options.sync then
      NioDurableFiles.openSyncedStream(path, options.mode)
    else
      writeStream(path, options.mode)

  override def writeBytes(path: IOPath, content: Array[Byte], options: WriteOptions): Unit =
    if options.sync then
      NioDurableFiles.writeBytesSynced(path, content, options.mode)
    else
      writeBytes(path, content, options.mode)

  override def moveIfAbsent(source: IOPath, target: IOPath): Boolean = NioDurableFiles.moveIfAbsent(
    source,
    target
  )

  override def atomicReplace(source: IOPath, target: IOPath): Unit = NioDurableFiles.atomicReplace(
    source,
    target
  )

  override def syncDirectory(path: IOPath): Unit = NioDurableFiles.syncDirectory(path)

  override def openFile(path: IOPath, options: OpenOptions): FileHandle = NioFileHandle.open(
    path,
    options
  )

  override def tryLock(path: IOPath): Option[FileLock] =
    FileLocks.tryLock(path)(NativeFileLock.lock)

  override def createTempFile(prefix: String, suffix: String, directory: Option[IOPath]): IOPath =
    val dir     = directory.map(toJavaFile).getOrElse(File(System.getProperty("java.io.tmpdir")))
    val dirPath = IOPath.parse(dir.getPath)
    createDirectory(dirPath)
    val tempFile =
      FileErrors.guard(dirPath, forWrite = true, opensFile = false)(
        File.createTempFile(prefix, suffix, dir)
      )
    IOPath.parse(tempFile.getPath)

  override def createTempDirectory(prefix: String, directory: Option[IOPath]): IOPath =
    val dir     = directory.map(toJavaFile).getOrElse(File(System.getProperty("java.io.tmpdir")))
    val dirPath = IOPath.parse(dir.getPath)
    createDirectory(dirPath)
    // Create temp file and convert to directory
    val tempDir =
      FileErrors.guard(dirPath, forWrite = true, opensFile = false)(
        File.createTempFile(prefix, "", dir)
      )
    tempDir.delete()
    tempDir.mkdir()
    IOPath.parse(tempDir.getPath)

  // Async operations (wrap sync operations in Future)
  override def readStringAsync(path: IOPath): Future[String] = Future(readString(path))

  override def readBytesAsync(path: IOPath): Future[Array[Byte]] = Future(readBytes(path))

  override def writeStringAsync(path: IOPath, content: String, mode: WriteMode): Future[Unit] =
    Future(writeString(path, content, mode))

  override def writeBytesAsync(path: IOPath, content: Array[Byte], mode: WriteMode): Future[Unit] =
    Future(writeBytes(path, content, mode))

  override def listAsync(path: IOPath, options: ListOptions): Future[Seq[IOPath]] = Future(
    list(path, options)
  )

  override def infoAsync(path: IOPath): Future[FileInfo] = Future(info(path))

  override def existsAsync(path: IOPath): Future[Boolean] = Future(exists(path))

  override def createSymlink(link: IOPath, target: IOPath): Unit =
    if LinktimeInfo.isWindows then
      throw UnsupportedOperationException(
        "createSymlink is not supported on Scala Native + Windows"
      )
    else
      Zone {
        val ret = unistd.symlink(toCString(target.path), toCString(link.path))
        if ret != 0 then
          throw errnoError(s"Failed to create symlink: ${link.path} -> ${target.path}")
      }

  override private[uni] def realPath(path: IOPath): IOPath = IOPath.parse(
    File(path.path).getCanonicalPath
  )

  override private[uni] def isSameFile(a: IOPath, b: IOPath): Boolean = isSameFile(
    toJavaFile(a),
    toJavaFile(b)
  )

  override def readSymlink(link: IOPath): IOPath =
    if LinktimeInfo.isWindows then
      throw UnsupportedOperationException("readSymlink is not supported on Scala Native + Windows")
    else
      Zone {
        // Buffer sized to PATH_MAX (4096). readlink truncates silently if the target
        // were longer, so we treat a full buffer as an error rather than returning
        // a corrupt path. In practice symlink targets cannot exceed PATH_MAX.
        val bufSize = 4096
        val buf     = stackalloc[Byte](bufSize)
        val len     = unistd.readlink(toCString(link.path), buf, (bufSize - 1).toUSize)
        if len < 0 then
          throw errnoError(s"Failed to read symlink: ${link.path}")
        if len.toInt == bufSize - 1 then
          throw IOOperationException(s"Symlink target too long: ${link.path}")
        buf(len.toInt) = 0.toByte
        IOPath.parse(fromCString(buf))
      }

  override def permissions(path: IOPath): PermSet = statFileInfo(path)
    ._1
    .getOrElse(throw statError(path, s"Failed to stat: ${path.path}"))

  override def setPermissions(path: IOPath, permissions: PermSet): Unit =
    if LinktimeInfo.isWindows then
      throw UnsupportedOperationException(
        "POSIX permissions are not supported on Scala Native + Windows"
      )
    else
      Zone {
        if statMod.chmod(toCString(path.path), permissions.bits.toUInt) != 0 then
          throw errnoError(s"Failed to chmod: ${path.path}")
      }

  override def owner(path: IOPath): String = statFileInfo(path)
    ._2
    .getOrElse(throw statError(path, s"Failed to get owner for: ${path.path}"))

  override def group(path: IOPath): String = statFileInfo(path)
    ._3
    .getOrElse(throw statError(path, s"Failed to get group for: ${path.path}"))

  private[io] def errnoError(
      message: String,
      err: CInt = scalanative.libc.errno.errno
  ): java.io.IOException =
    import scalanative.posix.errno.*
    val msg = s"${message}: ${fromCString(scalanative.libc.string.strerror(err))}"
    if err == ENOENT then
      NoSuchFileException(msg)
    else if err == EEXIST then
      FileAlreadyExistsException(msg)
    else if err == ENOTDIR then
      IOOperationException(msg, FileErrorCode.NotDirectory)
    else if err == EISDIR then
      IOOperationException(msg, FileErrorCode.IsDirectory)
    else if err == ENOTEMPTY then
      IOOperationException(msg, FileErrorCode.NotEmpty)
    else if err == EACCES || err == EPERM then
      IOOperationException(msg, FileErrorCode.PermissionDenied)
    else
      IOOperationException(msg)

  // statFileInfo hides errno (and has no POSIX data on Windows), so classify by path state
  private def statError(path: IOPath, message: String): java.io.IOException = FileErrors.toUni(
    java.io.IOException(message),
    path,
    forWrite = false,
    opensFile = false
  )

  private def statFileInfo(path: IOPath): (Option[PermSet], Option[String], Option[String]) =
    // POSIX perms/owner/group don't map to Windows (ACL-based). Return `None`s so the
    // Windows branch doesn't reference the `scalanative_stat`/`_lstat`/`_getpwuid`/`_getgrgid`
    // shims, which are POSIX-only.
    if LinktimeInfo.isWindows then
      (None, None, None)
    else
      Zone {
        val buf = stackalloc[statMod.stat]()
        if statMod.stat(toCString(path.path), buf) != 0 then
          (None, None, None)
        else
          val perms                  = Some(PermSet(buf.st_mode.toInt & PermSet.PermissionMask))
          val (ownerName, groupName) = ownerAndGroup(buf)
          (perms, ownerName, groupName)
      }

end FileSystemNative

/**
  * Scala Native FileSystem initialization.
  */
object FileSystemInit:
  // Register Native implementations
  FileSystem.setImplementation(FileSystemNative)
  IOWatch.setImplementation(IOWatchNative)

  /**
    * Ensures the FileSystem is initialized.
    */
  def init(): Unit = ()

end FileSystemInit
