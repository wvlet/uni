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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.js
import scala.scalajs.js.Dynamic.global as g
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.typedarray.Int8Array
import scala.scalajs.js.typedarray.Uint8Array
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import java.time.Instant

/**
  * Scala.js FileSystem implementation supporting both Node.js and browser environments.
  */
private[io] object FileSystemJS extends FileSystemBase:
  private given ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

  // Detect environment
  private def isNodeEnv: Boolean =
    js.typeOf(g.process) != "undefined" && !js.isUndefined(g.process.versions) &&
      !js.isUndefined(g.process.versions.node)

  private def isBrowserEnv: Boolean =
    js.typeOf(g.window) != "undefined" && js.typeOf(g.document) != "undefined"

  // Initialize platform settings
  if isNodeEnv then
    IOPath.separator = NodePathModule.sep
    IOPath.isWindows = NodeOSModule.platform() == "win32"
  else
    IOPath.separator = "/"
    IOPath.isWindows = false

  override def isBrowser: Boolean = isBrowserEnv
  override def isNode: Boolean    = isNodeEnv

  override def currentDirectory: IOPath =
    if isNodeEnv then
      IOPath.parse(g.process.cwd().asInstanceOf[String])
    else
      IOPath.parse("/")

  override def homeDirectory: IOPath =
    if isNodeEnv then
      IOPath.parse(NodeOSModule.homedir())
    else
      IOPath.parse("/home")

  override def tempDirectory: IOPath =
    if isNodeEnv then
      IOPath.parse(NodeOSModule.tmpdir())
    else
      IOPath.parse("/tmp")

  // ============================================================
  // Sync operations (Node.js only)
  // ============================================================

  private def requireNode(operation: String): Nothing =
    throw UnsupportedOperationException(
      s"${operation} is not supported in browser environment. Use async API instead."
    )

  override def exists(path: IOPath): Boolean =
    if isNodeEnv then
      try
        NodeFSModule.statSync(path.path)
        true
      catch
        case _: Throwable =>
          false
    else if isBrowserEnv then
      // Browser: check in-memory storage
      BrowserFileSystem.exists(path)
    else
      false

  override def isFile(path: IOPath): Boolean =
    if isNodeEnv then
      try
        NodeFSModule.statSync(path.path).isFile()
      catch
        case _: Throwable =>
          false
    else if isBrowserEnv then
      BrowserFileSystem.isFile(path)
    else
      false

  override def isDirectory(path: IOPath): Boolean =
    if isNodeEnv then
      try
        NodeFSModule.statSync(path.path).isDirectory()
      catch
        case _: Throwable =>
          false
    else if isBrowserEnv then
      BrowserFileSystem.isDirectory(path)
    else
      false

  override def info(path: IOPath): FileInfo =
    if isNodeEnv then
      try
        val stats    = NodeFSModule.lstatSync(path.path)
        val fileType = nodeFileType(stats)

        val modeBits = stats.mode & PermSet.PermissionMask
        FileInfo(
          path = path,
          fileType = fileType,
          size = stats.size.toLong,
          lastModified = Some(Instant.ofEpochMilli(stats.mtimeMs.toLong)),
          lastAccessed = Some(Instant.ofEpochMilli(stats.atimeMs.toLong)),
          createdAt = Some(Instant.ofEpochMilli(stats.birthtimeMs.toLong)),
          isReadable = true, // Node.js requires separate access check
          isWritable = true,
          isExecutable = (modeBits & PermSet.AnyExecute) != 0, // Check executable bits
          isHidden = path.fileName.startsWith("."),
          permissions = Some(PermSet(modeBits))
        )
      catch
        case _: Throwable =>
          FileInfo.notFound(path)
    else if isBrowserEnv then
      BrowserFileSystem.info(path)
    else
      FileInfo.notFound(path)

  override def readString(path: IOPath): String =
    if isNodeEnv then
      NodeErrors.wrap(NodeFSModule.readFileSync(path.path, "utf8"))
    else if isBrowserEnv then
      BrowserFileSystem.readString(path)
    else
      requireNode("readString")

  override def readBytes(path: IOPath): Array[Byte] =
    if isNodeEnv then
      val buffer = NodeErrors.wrap(NodeFSModule.readFileSync(path.path))
      uint8ArrayToByteArray(buffer)
    else if isBrowserEnv then
      BrowserFileSystem.readBytes(path)
    else
      requireNode("readBytes")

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
    if isNodeEnv then
      NodeFileInputStream.open(path)
    else if isBrowserEnv then
      ByteArrayInputStream(BrowserFileSystem.readBytes(path))
    else
      requireNode("readStream")

  override def writeStream(path: IOPath, mode: WriteMode): OutputStream = writeStream(
    path,
    WriteOptions.default.withMode(mode)
  )

  override def writeStream(path: IOPath, options: WriteOptions): OutputStream =
    if isNodeEnv then
      NodeErrors.wrap {
        ensureParentDirectory(path)
        NodeFileOutputStream(
          NodeFSModule.openSync(path.path, openFlags(options.mode)),
          options.sync
        )
      }
    else if isBrowserEnv then
      if options.sync then
        unsupportedInBrowser("writeStream with sync")
      FlushToFileOutputStream(path, options)
    else
      requireNode("writeStream")

  private def unsupportedInBrowser(operation: String): Nothing =
    throw UnsupportedOperationException(
      s"${operation} is not supported in browser environments: durable and atomic file operations need Node.js, JVM, or Scala Native"
    )

  private def openFlags(mode: WriteMode): String =
    mode match
      case WriteMode.CreateNew =>
        "wx"
      case WriteMode.Create =>
        "w"
      case WriteMode.Append =>
        "a"

  override def writeBytes(path: IOPath, content: Array[Byte], options: WriteOptions): Unit =
    if !options.sync then
      writeBytes(path, content, options.mode)
    else if isNodeEnv then
      NodeErrors.wrap {
        ensureParentDirectory(path)
        val fd = NodeFSModule.openSync(path.path, openFlags(options.mode))
        try
          val buffer = byteArrayToUint8Array(content)
          var offset = 0
          while offset < buffer.length do
            offset += NodeFSModule.writeSync(fd, buffer, offset, buffer.length - offset)
          NodeFSModule.fsyncSync(fd)
        finally
          NodeFSModule.closeSync(fd)
      }
    else if isBrowserEnv then
      unsupportedInBrowser("writeBytes with sync")
    else
      requireNode("writeBytes")

  override def moveIfAbsent(source: IOPath, target: IOPath): Boolean =
    if isNodeEnv then
      NodeErrors.wrap {
        if !NodeFSModule.statSync(source.path).isFile() then
          throw NoSuchFileException(s"Not a regular file: ${source.path}")
        ensureParentDirectory(target)
        val linked =
          try
            NodeFSModule.linkSync(source.path, target.path)
            true
          catch
            case e: js.JavaScriptException if NodeErrors.code(e).contains("EEXIST") =>
              false
        if linked then
          NodeFSModule.unlinkSync(source.path)
        linked
      }
    else if isBrowserEnv then
      unsupportedInBrowser("moveIfAbsent")
    else
      requireNode("moveIfAbsent")

  override def atomicReplace(source: IOPath, target: IOPath): Unit =
    if isNodeEnv then
      NodeErrors.wrap {
        ensureParentDirectory(target)
        NodeFSModule.renameSync(source.path, target.path)
      }
    else if isBrowserEnv then
      unsupportedInBrowser("atomicReplace")
    else
      requireNode("atomicReplace")

  override def syncDirectory(path: IOPath): Unit =
    // Windows cannot fsync a directory handle; browsers have no directory durability to control
    if isNodeEnv && !IOPath.isWindows then
      NodeErrors.wrap {
        val fd = NodeFSModule.openSync(path.path, "r")
        try NodeFSModule.fsyncSync(fd)
        finally NodeFSModule.closeSync(fd)
      }

  override def openFile(path: IOPath, options: OpenOptions): FileHandle =
    if isNodeEnv then
      if options.mode != OpenMode.Read then
        NodeErrors.wrap(ensureParentDirectory(path))
      NodeFileHandle.open(path, options)
    else if isBrowserEnv then
      unsupportedInBrowser("openFile")
    else
      requireNode("openFile")

  override def tryLock(path: IOPath): Option[FileLock] =
    throw UnsupportedOperationException(
      "tryLock is not supported on Scala.js: Node.js and browsers have no file lock API"
    )

  override def writeString(path: IOPath, content: String, mode: WriteMode): Unit =
    if isNodeEnv then
      ensureParentDirectory(path)
      NodeErrors.wrap {
        mode match
          case WriteMode.CreateNew =>
            val options = js.Dynamic.literal(flag = "wx", encoding = "utf8")
            NodeFSModule.writeFileSync(path.path, content, options.asInstanceOf[js.Object])
          case WriteMode.Create =>
            val options = js.Dynamic.literal(flag = "w", encoding = "utf8")
            NodeFSModule.writeFileSync(path.path, content, options.asInstanceOf[js.Object])
          case WriteMode.Append =>
            NodeFSModule.appendFileSync(path.path, content)
      }
    else if isBrowserEnv then
      BrowserFileSystem.writeString(path, content, mode)
    else
      requireNode("writeString")

  override def writeBytes(path: IOPath, content: Array[Byte], mode: WriteMode): Unit =
    if isNodeEnv then
      ensureParentDirectory(path)
      val buffer = byteArrayToUint8Array(content)
      NodeErrors.wrap {
        mode match
          case WriteMode.CreateNew =>
            val options = js.Dynamic.literal(flag = "wx")
            NodeFSModule.writeFileSync(path.path, buffer, options.asInstanceOf[js.Object])
          case WriteMode.Create =>
            val options = js.Dynamic.literal(flag = "w")
            NodeFSModule.writeFileSync(path.path, buffer, options.asInstanceOf[js.Object])
          case WriteMode.Append =>
            NodeFSModule.appendFileSync(path.path, buffer)
      }
    else if isBrowserEnv then
      BrowserFileSystem.writeBytes(path, content, mode)
    else
      requireNode("writeBytes")

  private def ensureParentDirectory(path: IOPath): Unit = path
    .parent
    .foreach { parent =>
      if !exists(parent) then
        createDirectory(parent)
    }

  override def list(path: IOPath, options: ListOptions): Seq[IOPath] =
    if isNodeEnv then
      if !isDirectory(path) then
        Seq.empty
      else
        val dirOptions = js.Dynamic.literal(withFileTypes = true)
        val entries    =
          try
            NodeErrors.wrap(NodeFSModule.readdirSync(path.path, dirOptions.asInstanceOf[js.Object]))
          catch
            case _: NoSuchFileException =>
              // Deleted after the isDirectory check
              js.Array[js.Dynamic]()

        var result = entries
          .toSeq
          .map { entry =>
            val dirent = entry.asInstanceOf[NodeDirent]
            path.resolve(dirent.name)
          }

        // Filter hidden files
        if !options.includeHidden then
          result = result.filterNot(_.fileName.startsWith("."))

        // Recursive listing
        if options.recursive then
          val maxDepth = options.maxDepth.getOrElse(Int.MaxValue)
          result = listRecursive(path, result, 1, maxDepth, options)

        // Filter by extension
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
    else if isBrowserEnv then
      BrowserFileSystem.list(path, options)
    else
      requireNode("list")

  override def listInfo(path: IOPath): Seq[FileInfo] =
    if isNodeEnv then
      // Plain names: each entry gets an lstat anyway
      val dirOptions = js.Dynamic.literal()
      val entries    =
        try
          NodeErrors.wrap(NodeFSModule.readdirSync(path.path, dirOptions.asInstanceOf[js.Object]))
        catch
          case _: NoSuchFileException =>
            js.Array[js.Dynamic]()
          case e: IOOperationException if e.code == FileErrorCode.NotDirectory =>
            js.Array[js.Dynamic]()
      val names = entries.map(_.asInstanceOf[String]).toArray
      scala.util.Sorting.quickSort(names)
      names
        .toSeq
        .flatMap { name =>
          val child = IOPath(path.segments :+ name, path.isAbsolute)
          try
            val stats = NodeErrors.wrap(NodeFSModule.lstatSync(child.path))
            Some(
              FileInfo.listed(
                child,
                nodeFileType(stats),
                stats.size.toLong,
                stats.mtimeMs.toLong,
                Some(PermSet(stats.mode & PermSet.PermissionMask))
              )
            )
          catch
            case _: NoSuchFileException =>
              // Deleted after the directory read
              None
            // On Windows, a file that is being deleted denies access
            case e: IOOperationException
                if e.code == FileErrorCode.PermissionDenied && IOPath.isWindows && !exists(child) =>
              None
        }
    else if isBrowserEnv then
      BrowserFileSystem.listInfo(path)
    else
      requireNode("listInfo")

  private def nodeFileType(stats: NodeStats): FileType =
    if stats.isFile() then
      FileType.File
    else if stats.isDirectory() then
      FileType.Directory
    else if stats.isSymbolicLink() then
      FileType.SymbolicLink
    else
      FileType.Other

  private def isDirectoryNoFollow(path: IOPath): Boolean =
    try
      NodeFSModule.lstatSync(path.path).isDirectory()
    catch
      case _: Throwable =>
        false

  private def listRecursive(
      base: IOPath,
      current: Seq[IOPath],
      depth: Int,
      maxDepth: Int,
      options: ListOptions
  ): Seq[IOPath] =
    if depth >= maxDepth then
      current
    else
      val subdirs    = current.filter(isDirectoryNoFollow)
      val subentries = subdirs.flatMap { dir =>
        val dirOptions = js.Dynamic.literal(withFileTypes = true)
        try
          val entries = NodeFSModule.readdirSync(dir.path, dirOptions.asInstanceOf[js.Object])
          entries
            .toSeq
            .map { entry =>
              val dirent = entry.asInstanceOf[NodeDirent]
              dir.resolve(dirent.name)
            }
            .filterNot(p => !options.includeHidden && p.fileName.startsWith("."))
        catch
          case _: Throwable =>
            Seq.empty
      }
      if subentries.isEmpty then
        current
      else
        current ++ listRecursive(base, subentries, depth + 1, maxDepth, options)

  override def createDirectory(path: IOPath): Unit =
    if isNodeEnv then
      val options = js.Dynamic.literal(recursive = true)
      NodeErrors.wrap(NodeFSModule.mkdirSync(path.path, options.asInstanceOf[js.Object]))
    else if isBrowserEnv then
      BrowserFileSystem.createDirectory(path)
    else
      requireNode("createDirectory")

  override def delete(path: IOPath): Boolean =
    if isNodeEnv then
      try
        // lstat, so a link to a folder is unlinked like a file
        if NodeErrors.wrap(NodeFSModule.lstatSync(path.path)).isDirectory() then
          try
            NodeErrors.wrap(
              NodeFSModule.rmdirSync(path.path, js.Dynamic.literal().asInstanceOf[js.Object])
            )
          catch
            // POSIX lets rmdir report a non-empty folder as EEXIST
            case e: FileAlreadyExistsException =>
              throw IOOperationException(e.getMessage, FileErrorCode.NotEmpty, e)
        else
          NodeErrors.wrap(NodeFSModule.unlinkSync(path.path))
        true
      catch
        case _: NoSuchFileException =>
          false
    else if isBrowserEnv then
      BrowserFileSystem.delete(path)
    else
      requireNode("delete")

  override def deleteRecursively(path: IOPath): Boolean =
    if isNodeEnv then
      try
        if isDirectory(path) then
          // fs.rmdir with `recursive` is deprecated (DEP0147); fs.rm replaces it
          val options = js.Dynamic.literal(recursive = true, force = true)
          NodeErrors.wrap(NodeFSModule.rmSync(path.path, options.asInstanceOf[js.Object]))
          true
        else
          NodeErrors.wrap(NodeFSModule.unlinkSync(path.path))
          true
      catch
        case _: NoSuchFileException =>
          false
    else if isBrowserEnv then
      BrowserFileSystem.deleteRecursively(path)
    else
      requireNode("deleteRecursively")

  override def copy(source: IOPath, target: IOPath, options: CopyOptions): Unit =
    if isNodeEnv then
      NodeErrors.wrap {
        ensureParentDirectory(target)
        if isDirectory(source) && options.recursive then
          createDirectory(target)
          val guard = CopyGuard(source, target, realPath(source).path, realPath(target).path)

          def copyFolder(from: IOPath, to: IOPath, entered: List[String]): Unit =
            val real = realPath(from).path
            guard.checkFolder(from.path, real, entered)
            createDirectory(to)
            list(from, ListOptions(includeHidden = true)).foreach { entry =>
              val targetEntry = to.resolve(entry.relativeTo(from))
              if isDirectory(entry) then
                copyFolder(entry, targetEntry, real :: entered)
              else
                copyNodeFile(entry, targetEntry, options.overwrite)
            }

          copyFolder(source, target, Nil)
        else
          copyNodeFile(source, target, options.overwrite)
      }
    else if isBrowserEnv then
      BrowserFileSystem.copy(source, target, options)
    else
      requireNode("copy")

  private def copyNodeFile(source: IOPath, target: IOPath, overwrite: Boolean): Unit =
    val failIfExists = 1 // COPYFILE_EXCL
    if !overwrite then
      NodeFSModule.copyFileSync(source.path, target.path, failIfExists)
    else if info(target).fileType == FileType.SymbolicLink && !isSameEntry(source, target) then
      // copyFileSync would write to the file that the link points to. The source may lead through
      // the link, too
      val realSource = realPath(source)
      checkReadable(realSource)
      NodeFSModule.unlinkSync(target.path)
      NodeFSModule.copyFileSync(realSource.path, target.path, failIfExists)
    else
      NodeFSModule.copyFileSync(source.path, target.path, 0)

  /** Reads one byte, since a folder opens like a file */
  private def checkReadable(path: IOPath): Unit =
    val fd = NodeFSModule.openSync(path.path, "r")
    try NodeFSModule.readSync(fd, Uint8Array(1), 0, 1, null)
    finally NodeFSModule.closeSync(fd)

  /** Whether two paths name one folder entry. A link and its target are separate entries. */
  private def isSameEntry(a: IOPath, b: IOPath): Boolean =
    val id = nodeFileId(b, followLinks = false)
    id.isDefined && id == nodeFileId(a, followLinks = false)

  override def move(source: IOPath, target: IOPath, overwrite: Boolean): Unit =
    if isNodeEnv then
      // Unlike exists, info finds a link to nothing
      if !overwrite && info(target).fileType != FileType.NotFound then
        throw FileAlreadyExistsException(target.path)
      NodeErrors.wrap {
        ensureParentDirectory(target)
        NodeFSModule.renameSync(source.path, target.path)
      }
    else if isBrowserEnv then
      BrowserFileSystem.move(source, target, overwrite)
    else
      requireNode("move")

  override def createTempFile(prefix: String, suffix: String, directory: Option[IOPath]): IOPath =
    if isNodeEnv then
      val dir = directory.getOrElse(tempDirectory)
      // Generate random file names and try to create atomically
      var attempts = 0
      while attempts < 100 do
        val randomPart = scala.util.Random.alphanumeric.take(8).mkString
        val tempPath   = dir.resolve(s"${prefix}${randomPart}${suffix}")
        try
          writeString(tempPath, "", WriteMode.CreateNew)
          return tempPath
        catch
          case _: FileAlreadyExistsException =>
          // File exists, try again with different random name
        attempts += 1
      throw IOOperationException("Failed to create temporary file after 100 attempts")
    else if isBrowserEnv then
      BrowserFileSystem.createTempFile(prefix, suffix, directory)
    else
      requireNode("createTempFile")

  override def createTempDirectory(prefix: String, directory: Option[IOPath]): IOPath =
    if isNodeEnv then
      val dir = directory.map(_.path).getOrElse(NodeOSModule.tmpdir())
      IOPath.parse(NodeErrors.wrap(NodeFSModule.mkdtempSync(s"${dir}/${prefix}")))
    else if isBrowserEnv then
      BrowserFileSystem.createTempDirectory(prefix, directory)
    else
      requireNode("createTempDirectory")

  // ============================================================
  // Async operations
  // ============================================================

  override def readStringAsync(path: IOPath): Future[String] =
    if isNodeEnv then
      promiseToFuture(NodeFSModule.promises.readFile(path.path, "utf8"))
    else if isBrowserEnv then
      BrowserFileSystem.readStringAsync(path)
    else
      Future.failed(UnsupportedOperationException("No file system available"))

  override def readBytesAsync(path: IOPath): Future[Array[Byte]] =
    if isNodeEnv then
      promiseToFuture(NodeFSModule.promises.readFile(path.path)).map(uint8ArrayToByteArray)
    else if isBrowserEnv then
      BrowserFileSystem.readBytesAsync(path)
    else
      Future.failed(UnsupportedOperationException("No file system available"))

  override def writeStringAsync(path: IOPath, content: String, mode: WriteMode): Future[Unit] =
    if isNodeEnv then
      ensureParentDirectoryAsync(path).flatMap { _ =>
        val flag =
          mode match
            case WriteMode.CreateNew =>
              "wx"
            case WriteMode.Create =>
              "w"
            case WriteMode.Append =>
              "a"
        val options = js.Dynamic.literal(flag = flag, encoding = "utf8")
        promiseToFuture(
          NodeFSModule.promises.writeFile(path.path, content, options.asInstanceOf[js.Object])
        )
      }
    else if isBrowserEnv then
      BrowserFileSystem.writeStringAsync(path, content, mode)
    else
      Future.failed(UnsupportedOperationException("No file system available"))

  override def writeBytesAsync(path: IOPath, content: Array[Byte], mode: WriteMode): Future[Unit] =
    if isNodeEnv then
      ensureParentDirectoryAsync(path).flatMap { _ =>
        val flag =
          mode match
            case WriteMode.CreateNew =>
              "wx"
            case WriteMode.Create =>
              "w"
            case WriteMode.Append =>
              "a"
        val buffer  = byteArrayToUint8Array(content)
        val options = js.Dynamic.literal(flag = flag)
        promiseToFuture(
          NodeFSModule.promises.writeFile(path.path, buffer, options.asInstanceOf[js.Object])
        )
      }
    else if isBrowserEnv then
      BrowserFileSystem.writeBytesAsync(path, content, mode)
    else
      Future.failed(UnsupportedOperationException("No file system available"))

  private def ensureParentDirectoryAsync(path: IOPath): Future[Unit] =
    path.parent match
      case Some(parent) =>
        existsAsync(parent).flatMap { exists =>
          if exists then
            Future.successful(())
          else
            val options = js.Dynamic.literal(recursive = true)
            promiseToFuture(
              NodeFSModule.promises.mkdir(parent.path, options.asInstanceOf[js.Object])
            )
        }
      case None =>
        Future.successful(())

  override def listAsync(path: IOPath, options: ListOptions): Future[Seq[IOPath]] =
    if isNodeEnv then
      val dirOptions = js.Dynamic.literal(withFileTypes = true)
      promiseToFuture(NodeFSModule.promises.readdir(path.path, dirOptions.asInstanceOf[js.Object]))
        .map { entries =>
          var result = entries
            .toSeq
            .map { entry =>
              val dirent = entry.asInstanceOf[NodeDirent]
              path.resolve(dirent.name)
            }

          if !options.includeHidden then
            result = result.filterNot(_.fileName.startsWith("."))

          if options.extensions.nonEmpty then
            val exts = options.extensions.map(_.toLowerCase).toSet
            result = result.filter { p =>
              val ext = p.extension.toLowerCase
              ext.nonEmpty && exts.contains(ext)
            }

          result
        }
    else if isBrowserEnv then
      BrowserFileSystem.listAsync(path, options)
    else
      Future.failed(UnsupportedOperationException("No file system available"))

  override def infoAsync(path: IOPath): Future[FileInfo] =
    if isNodeEnv then
      promiseToFuture(NodeFSModule.promises.stat(path.path))
        .map { stats =>
          val fileType = nodeFileType(stats)

          val modeBits = stats.mode & PermSet.PermissionMask
          FileInfo(
            path = path,
            fileType = fileType,
            size = stats.size.toLong,
            lastModified = Some(Instant.ofEpochMilli(stats.mtimeMs.toLong)),
            lastAccessed = Some(Instant.ofEpochMilli(stats.atimeMs.toLong)),
            createdAt = Some(Instant.ofEpochMilli(stats.birthtimeMs.toLong)),
            isReadable = true,
            isWritable = true,
            isExecutable = (modeBits & PermSet.AnyExecute) != 0,
            isHidden = path.fileName.startsWith("."),
            permissions = Some(PermSet(modeBits))
          )
        }
        .recover { case _: Throwable =>
          FileInfo.notFound(path)
        }
    else if isBrowserEnv then
      BrowserFileSystem.infoAsync(path)
    else
      Future.failed(UnsupportedOperationException("No file system available"))

  override def existsAsync(path: IOPath): Future[Boolean] =
    if isNodeEnv then
      promiseToFuture(NodeFSModule.promises.access(path.path))
        .map(_ => true)
        .recover { case _: Throwable =>
          false
        }
    else if isBrowserEnv then
      BrowserFileSystem.existsAsync(path)
    else
      Future.failed(UnsupportedOperationException("No file system available"))

  // ============================================================
  // Utility methods
  // ============================================================

  private def promiseToFuture[T](promise: js.Promise[T]): Future[T] =
    val p = Promise[T]()
    promise.`then`[Unit](
      { (value: T) =>
        p.success(value);
        ()
      },
      { (error: Any) =>
        p.failure(NodeErrors.toThrowable(error))
        ()
      }
    )
    p.future

  private def uint8ArrayToByteArray(arr: Uint8Array): Array[Byte] =
    val result = new Array[Byte](arr.length)
    var i      = 0
    while i < arr.length do
      result(i) = arr(i).toByte
      i += 1
    result

  private def byteArrayToUint8Array(arr: Array[Byte]): Uint8Array =
    val result = new Uint8Array(arr.length)
    var i      = 0
    while i < arr.length do
      result(i) = (arr(i) & 0xff).toShort
      i += 1
    result

  /** Writes to an open file through a small buffer */
  private class NodeFileOutputStream(fd: Int, sync: Boolean) extends OutputStream:
    private val buffer = Uint8Array(64 * 1024)
    private var count  = 0
    // The bytes of the buffer that are in the file already, also after a failed write
    private var written = 0
    private var closed  = false

    override def write(b: Int): Unit =
      requireOpen()
      if count == buffer.length then
        writeBuffer()
      buffer(count) = (b & 0xff).toShort
      count += 1

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit =
      if offset < 0 || length < 0 || length > bytes.length - offset then
        throw IndexOutOfBoundsException(
          s"offset ${offset}, length ${length}, array size ${bytes.length}"
        )
      requireOpen()
      var i   = offset
      val end = offset + length
      while i < end do
        if count == buffer.length then
          writeBuffer()
        val n = math.min(end - i, buffer.length - count)
        var k = 0
        while k < n do
          buffer(count + k) = (bytes(i + k) & 0xff).toShort
          k += 1
        i += n
        count += n

    override def flush(): Unit =
      if !closed then
        writeBuffer()

    override def close(): Unit =
      if !closed then
        closed = true
        NodeErrors.wrap {
          try
            writeBuffer()
            if sync then
              NodeFSModule.fsyncSync(fd)
          finally
            NodeFSModule.closeSync(fd)
        }

    private def requireOpen(): Unit =
      if closed then
        throw java.io.IOException("The stream is closed")

    private def writeBuffer(): Unit = NodeErrors.wrap {
      while written < count do
        written += NodeFSModule.writeSync(fd, buffer, written, count - written)
      written = 0
      count = 0
    }

  end NodeFileOutputStream

  /**
    * An OutputStream for browsers that buffers writes in memory and flushes to the file system on
    * close.
    */
  private class FlushToFileOutputStream(path: IOPath, options: WriteOptions)
      extends ByteArrayOutputStream:
    private var closed = false

    override def close(): Unit =
      if !closed then
        FileSystemJS.writeBytes(path, toByteArray, options)
        closed = true
      super.close()

  end FlushToFileOutputStream

  override def createSymlink(link: IOPath, target: IOPath): Unit =
    if isNodeEnv then
      NodeErrors.wrap(NodeFSModule.symlinkSync(target.path, link.path))
    else if isBrowserEnv then
      BrowserFileSystem.createSymlink(link, target)
    else
      requireNode("createSymlink")

  override def readSymlink(link: IOPath): IOPath =
    if isNodeEnv then
      IOPath.parse(NodeErrors.wrap(NodeFSModule.readlinkSync(link.path)))
    else if isBrowserEnv then
      BrowserFileSystem.readSymlink(link)
    else
      requireNode("readSymlink")

  override private[uni] def realPath(path: IOPath): IOPath =
    if isNodeEnv then
      // Unlike realpathSync, its native variant gives the letter case on the disk
      IOPath.parse(
        NodeErrors.wrap(NodeFSModule.realpathSync.native(path.path).asInstanceOf[String])
      )
    else
      // Browser storage has no links
      path

  override private[uni] def isSameFile(a: IOPath, b: IOPath): Boolean =
    if isNodeEnv then
      val id = nodeFileId(b)
      id.isDefined && id == nodeFileId(a)
    else
      a == b && exists(a)

  private def nodeFileId(path: IOPath, followLinks: Boolean = true): Option[String] =
    try
      // File numbers on Windows don't fit in a Double
      val bigint = js.Dynamic.literal(bigint = true)
      val stats  = NodeErrors.wrap {
        if followLinks then
          NodeFSModule.statSync(path.path, bigint)
        else
          NodeFSModule.lstatSync(path.path, bigint)
      }
      Some(s"${stats.dev}:${stats.ino}")
    catch
      case _: NoSuchFileException =>
        None

  override def permissions(path: IOPath): PermSet =
    if isNodeEnv then
      val stats = NodeErrors.wrap(NodeFSModule.statSync(path.path))
      PermSet(stats.mode & PermSet.PermissionMask)
    else
      throw UnsupportedOperationException(
        "POSIX permissions are not supported in browser environment"
      )

  override def setPermissions(path: IOPath, permissions: PermSet): Unit =
    if isNodeEnv then
      NodeErrors.wrap(NodeFSModule.chmodSync(path.path, permissions.bits))
    else
      throw UnsupportedOperationException(
        "POSIX permissions are not supported in browser environment"
      )

end FileSystemJS

/**
  * Scala.js FileSystem initialization.
  */
object FileSystemInit:
  // Register JS implementations
  FileSystem.setImplementation(FileSystemJS)
  IOWatch.setImplementation(IOWatchJS)

  /**
    * Ensures the FileSystem is initialized.
    */
  def init(): Unit = ()

end FileSystemInit
