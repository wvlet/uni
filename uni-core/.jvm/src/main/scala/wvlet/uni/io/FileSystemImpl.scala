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
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant
import java.util.Comparator
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*

/**
  * JVM implementation of FileSystem using Java NIO.
  */
private[io] object FileSystemJvm extends FileSystemBase:
  // Initialize platform settings
  IOPath.separator = File.separator
  IOPath.isWindows = System.getProperty("os.name", "").toLowerCase.contains("win")

  private given ExecutionContext = ExecutionContext.global

  private def toNioPath(path: IOPath): Path = Paths.get(path.path)

  private def fromNioPath(path: Path): IOPath = IOPath.parse(path.toString)

  override def currentDirectory: IOPath = IOPath.parse(System.getProperty("user.dir", "."))

  override def homeDirectory: IOPath = IOPath.parse(System.getProperty("user.home", "."))

  override def tempDirectory: IOPath = IOPath.parse(System.getProperty("java.io.tmpdir", "/tmp"))

  override def isBrowser: Boolean = false
  override def isNode: Boolean    = false

  override def exists(path: IOPath): Boolean = Files.exists(toNioPath(path))

  override def isFile(path: IOPath): Boolean = Files.isRegularFile(toNioPath(path))

  override def isDirectory(path: IOPath): Boolean = Files.isDirectory(toNioPath(path))

  override def info(path: IOPath): FileInfo =
    val nioPath = toNioPath(path)
    // A missing path throws NoSuchFileException from readAttributes, so no separate exists check
    try
      // Try PosixFileAttributes first (extends BasicFileAttributes), fall back to basic
      val (attrs, perms, fileOwner, fileGroup) =
        try
          val posixAttrs = Files.readAttributes(
            nioPath,
            classOf[PosixFileAttributes],
            LinkOption.NOFOLLOW_LINKS
          )
          (
            posixAttrs: BasicFileAttributes,
            Some(posixPermsToPermSet(posixAttrs.permissions())),
            Option(posixAttrs.owner()).map(_.getName),
            Option(posixAttrs.group()).map(_.getName)
          )
        catch
          case _: UnsupportedOperationException =>
            val basicAttrs = Files.readAttributes(
              nioPath,
              classOf[BasicFileAttributes],
              LinkOption.NOFOLLOW_LINKS
            )
            // Files.getOwner works on non-POSIX filesystems (e.g., Windows/NTFS)
            val fallbackOwner =
              try
                Option(Files.getOwner(nioPath)).map(_.getName)
              catch
                case _: UnsupportedOperationException =>
                  None
            (basicAttrs, None, fallbackOwner, None)

      val fileType = nioFileType(attrs)

      FileInfo(
        path = path,
        fileType = fileType,
        size = attrs.size(),
        lastModified = Some(attrs.lastModifiedTime().toInstant),
        lastAccessed = Some(attrs.lastAccessTime().toInstant),
        createdAt = Some(attrs.creationTime().toInstant),
        isReadable = Files.isReadable(nioPath),
        isWritable = Files.isWritable(nioPath),
        isExecutable = Files.isExecutable(nioPath),
        isHidden = Files.isHidden(nioPath),
        permissions = perms,
        owner = fileOwner,
        group = fileGroup
      )
    catch
      case _: Throwable =>
        // A missing path, or one deleted while its attributes are read
        FileInfo.notFound(path)

    end try

  end info

  override def readString(path: IOPath): String =
    FileErrors.guard(path) {
      Files.readString(toNioPath(path), StandardCharsets.UTF_8)
    }

  override def readBytes(path: IOPath): Array[Byte] =
    FileErrors.guard(path) {
      Files.readAllBytes(toNioPath(path))
    }

  override def readLines(path: IOPath): Seq[String] =
    FileErrors.guard(path) {
      Files.readAllLines(toNioPath(path), StandardCharsets.UTF_8).asScala.toSeq
    }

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
    val in = FileErrors.guard(path)(Files.newInputStream(toNioPath(path)))
    FileErrors.GuardedInputStream(in, path)

  private def createParentDirectories(path: IOPath): Unit =
    val parent = toNioPath(path).getParent
    if parent != null && !Files.exists(parent) then
      FileErrors.guard(fromNioPath(parent), forWrite = true, opensFile = false)(
        Files.createDirectories(parent)
      )

  override def writeStream(path: IOPath, mode: WriteMode): OutputStream =
    createParentDirectories(path)
    val options = NioDurableFiles.openOptions(mode)
    val out     =
      FileErrors.guard(path, forWrite = true)(Files.newOutputStream(toNioPath(path), options*))
    FileErrors.GuardedOutputStream(out, path)

  override def writeString(path: IOPath, content: String, mode: WriteMode): Unit =
    createParentDirectories(path)
    val options = NioDurableFiles.openOptions(mode)
    FileErrors.guard(path, forWrite = true) {
      Files.writeString(toNioPath(path), content, StandardCharsets.UTF_8, options*)
    }

  override def writeBytes(path: IOPath, content: Array[Byte], mode: WriteMode): Unit =
    createParentDirectories(path)
    val options = NioDurableFiles.openOptions(mode)
    FileErrors.guard(path, forWrite = true) {
      Files.write(toNioPath(path), content, options*)
    }

  override def list(path: IOPath, options: ListOptions): Seq[IOPath] =
    val nioPath = toNioPath(path)
    if !Files.isDirectory(nioPath) then
      Seq.empty
    else
      val maxDepth =
        if options.recursive then
          options.maxDepth.getOrElse(Int.MaxValue)
        else
          1

      var result = FileErrors
        .guard(path, opensFile = false)(walkTolerant(nioPath, maxDepth))
        .map(fromNioPath)

      // Filter hidden files
      if !options.includeHidden then
        result = result.filterNot { p =>
          try
            Files.isHidden(toNioPath(p))
          catch
            case _: Exception =>
              false
        }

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

    end if

  end list

  override def listInfo(path: IOPath): Seq[FileInfo] =
    val nioPath = toNioPath(path)
    val names   =
      try
        val stream = Files.newDirectoryStream(nioPath)
        try
          val b = Array.newBuilder[String]
          stream.forEach(p => b += p.getFileName.toString)
          b.result()
        finally
          stream.close()
      catch
        case _: java.nio.file.NoSuchFileException | _: java.nio.file.NotDirectoryException =>
          Array.empty[String]
        case e: java.io.IOException =>
          throw FileErrors.toUni(e, path, forWrite = false, opensFile = false)
    scala.util.Sorting.quickSort(names)
    val result = Seq.newBuilder[FileInfo]
    names.foreach { name =>
      listedInfo(path.resolve(name), nioPath.resolve(name)).foreach(result += _)
    }
    result.result()

  end listInfo

  // POSIX attributes carry the permission bits in the same lstat as the basic ones
  private lazy val posixAttributes: Boolean = java
    .nio
    .file
    .FileSystems
    .getDefault
    .supportedFileAttributeViews()
    .contains("posix")

  private def listedInfo(path: IOPath, nioPath: Path): Option[FileInfo] =
    try
      val (attrs, perms) =
        if posixAttributes then
          val a = Files.readAttributes(
            nioPath,
            classOf[PosixFileAttributes],
            LinkOption.NOFOLLOW_LINKS
          )
          (a: BasicFileAttributes, Some(posixPermsToPermSet(a.permissions())))
        else
          val a = Files.readAttributes(
            nioPath,
            classOf[BasicFileAttributes],
            LinkOption.NOFOLLOW_LINKS
          )
          (a, None)
      Some(
        FileInfo.listed(
          path,
          nioFileType(attrs),
          attrs.size(),
          attrs.lastModifiedTime().toMillis,
          perms
        )
      )
    catch
      case _: java.nio.file.NoSuchFileException =>
        // Deleted after the directory read
        None
      case e: java.io.IOException =>
        throw FileErrors.toUni(e, path, forWrite = false, opensFile = false)

  // Links and other reparse points first: on Windows an NTFS junction reports both isDirectory
  // and isOther, and must not pass as a plain directory
  private def nioFileType(attrs: BasicFileAttributes): FileType =
    if attrs.isSymbolicLink then
      FileType.SymbolicLink
    else if attrs.isOther then
      FileType.Other
    else if attrs.isRegularFile then
      FileType.File
    else if attrs.isDirectory then
      FileType.Directory
    else
      FileType.Other

  /**
    * Walks the tree in pre-order like Files.walk, but skips entries deleted concurrently during the
    * walk instead of failing with NoSuchFileException. A root that is a link is followed, and its
    * entries keep the link's path. Links and junctions below the root are listed, not followed.
    */
  private def walkTolerant(root: Path, maxDepth: Int): Seq[Path] =
    if Files.isSymbolicLink(root) then
      try
        val target = root.toRealPath()
        walkFolder(target, maxDepth).map(p => root.resolve(target.relativize(p)))
      catch
        case _: java.nio.file.NoSuchFileException =>
          Seq.empty
    else
      walkFolder(root, maxDepth)

  private def walkFolder(root: Path, maxDepth: Int): Seq[Path] =
    val result = Seq.newBuilder[Path]
    Files.walkFileTree(
      root,
      java.util.EnumSet.noneOf(classOf[java.nio.file.FileVisitOption]),
      maxDepth,
      new SimpleFileVisitor[Path]:
        override def preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
          // Listing one folder is short, but a walk may take minutes
          if maxDepth > 1 && Thread.currentThread().isInterrupted then
            throw java.io.InterruptedIOException(s"Listing ${root} was interrupted")
          if dir != root then
            result += dir
          // The walk goes into Windows junctions
          if dir == root || nioFileType(attrs) == FileType.Directory then
            FileVisitResult.CONTINUE
          else
            FileVisitResult.SKIP_SUBTREE

        override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
          // With maxDepth = 0, the root itself arrives here
          if file != root then
            result += file
          FileVisitResult.CONTINUE

        override def visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
          exc match
            // The walk opens a junction first, which fails when its target is gone or unreadable
            case _ if file != root && isJunction(file) =>
              result += file
              FileVisitResult.CONTINUE
            case _: java.nio.file.NoSuchFileException =>
              FileVisitResult.CONTINUE
            case _ =>
              throw exc

        override def postVisitDirectory(dir: Path, exc: java.io.IOException): FileVisitResult =
          exc match
            case null | _: java.nio.file.NoSuchFileException =>
              FileVisitResult.CONTINUE
            case _ =>
              throw exc
    )
    result.result()

  end walkFolder

  override def createDirectory(path: IOPath): Unit =
    FileErrors.guard(path, forWrite = true, opensFile = false)(
      Files.createDirectories(toNioPath(path))
    )

  override def delete(path: IOPath): Boolean =
    FileErrors.guard(path, forWrite = true, opensFile = false)(
      Files.deleteIfExists(toNioPath(path))
    )

  override def deleteRecursively(path: IOPath): Boolean =
    val nioPath = toNioPath(path)
    if !Files.exists(nioPath) then
      false
    else
      if Files.isDirectory(nioPath) then
        Files.walkFileTree(
          nioPath,
          new SimpleFileVisitor[Path]:
            // The walk goes into Windows junctions, and would delete the files of their targets
            override def preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
              if nioFileType(attrs) == FileType.Directory then
                FileVisitResult.CONTINUE
              else
                deleteEntry(dir)
                FileVisitResult.SKIP_SUBTREE

            override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
              deleteEntry(file)
              FileVisitResult.CONTINUE

            override def visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
              exc match
                // The walk opens a junction first, which fails when its target is gone or unreadable
                case _ if isJunction(file) =>
                  deleteEntry(file)
                  FileVisitResult.CONTINUE
                case _: java.nio.file.NoSuchFileException =>
                  FileVisitResult.CONTINUE
                case _ =>
                  throw FileErrors.toUni(exc, fromNioPath(file), forWrite = true, opensFile = false)

            override def postVisitDirectory(dir: Path, exc: java.io.IOException): FileVisitResult =
              exc match
                case null | _: java.nio.file.NoSuchFileException =>
                  deleteEntry(dir)
                  FileVisitResult.CONTINUE
                case _ =>
                  throw FileErrors.toUni(exc, fromNioPath(dir), forWrite = true, opensFile = false)
        )
      else
        deleteEntry(nioPath)
      end if
      true
    end if

  end deleteRecursively

  /** Whether the path is a Windows junction or another reparse point that isn't a symbolic link. */
  private def isJunction(p: Path): Boolean =
    try
      Files.readAttributes(p, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS).isOther
    catch
      case _: java.io.IOException =>
        false

  /** Deletes one entry; one deleted concurrently is no error. */
  private def deleteEntry(p: Path): Unit =
    FileErrors.guard(fromNioPath(p), forWrite = true, opensFile = false)(Files.deleteIfExists(p))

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
    try
      copyNio(source, target, options, deletesSource)
    catch
      case e: java.io.IOException =>
        throw copyError(e, source, target)

  private def copyError(
      e: java.io.IOException,
      source: IOPath,
      target: IOPath
  ): java.io.IOException =
    val failed =
      e match
        case f: java.nio.file.FileSystemException if f.getFile != null =>
          IOPath.parse(f.getFile)
        case _ =>
          target
    val readsSource = toNioPath(failed).startsWith(toNioPath(source))
    FileErrors.toUni(e, failed, forWrite = !readsSource)

  private def copyNio(
      source: IOPath,
      target: IOPath,
      options: CopyOptions,
      deletesSource: Boolean
  ): Unit =
    val sourcePath = toNioPath(source)
    val targetPath = toNioPath(target)

    val copyOptions = scala.collection.mutable.ArrayBuffer.empty[java.nio.file.CopyOption]
    if options.overwrite then
      copyOptions += StandardCopyOption.REPLACE_EXISTING
    if options.preserveAttributes then
      copyOptions += StandardCopyOption.COPY_ATTRIBUTES

    if Files.isDirectory(sourcePath) && options.recursive then
      // Without FOLLOW_LINKS, a link to a folder arrives as a file, and Files.copy makes an empty
      // folder of it
      Files.createDirectories(targetPath)
      val guard = CopyGuard(
        source,
        target,
        sourcePath.toRealPath().toString,
        targetPath.toRealPath().toString
      )
      // Deleting a link to a folder keeps the files of the folder
      val deletesFolder = deletesSource && info(source).fileType == FileType.Directory
      Files.walkFileTree(
        sourcePath,
        java.util.EnumSet.of(java.nio.file.FileVisitOption.FOLLOW_LINKS),
        Int.MaxValue,
        new SimpleFileVisitor[Path]:
          override def visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
            exc match
              case _: java.nio.file.FileSystemLoopException =>
                throw guard.linkCycle(file.toString)
              case _ =>
                throw exc
          override def preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
            guard.checkTarget(dir.toRealPath().toString)
            val targetDir = targetPath.resolve(sourcePath.relativize(dir))
            if !Files.exists(targetDir) then
              Files.createDirectories(targetDir)
            if deletesFolder then
              guard.checkMoveTarget(targetDir.toString, targetDir.toRealPath().toString)
            FileVisitResult.CONTINUE
          override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
            val targetFile = targetPath.resolve(sourcePath.relativize(file))
            // checkMoveTarget covers moves: a file met again here is outside of the source
            copyFile(file, targetFile, copyOptions.toSeq, deletesSource = false)
            FileVisitResult.CONTINUE
      )
    else
      // Create parent directories if needed
      val parent = targetPath.getParent
      if parent != null && !Files.exists(parent) then
        Files.createDirectories(parent)
      copyFile(sourcePath, targetPath, copyOptions.toSeq, deletesSource)
    end if

  end copyNio

  private def copyFile(
      source: Path,
      target: Path,
      options: Seq[java.nio.file.CopyOption],
      deletesSource: Boolean
  ): Unit =
    val replaces =
      options.contains(StandardCopyOption.REPLACE_EXISTING) &&
        Files.exists(target, LinkOption.NOFOLLOW_LINKS)
    val sameFile = replaces && Files.exists(target) && Files.isSameFile(source, target)
    if !replaces then
      Files.copy(source, target, options*)
    else if sameFile && isSameEntry(source, target) then
      if deletesSource then
        throw IOOperationException(s"Can't move ${source} to ${target}: both are the same file")
    else
      val replacesLink = Files.isSymbolicLink(target)
      if replacesLink || !sameFile then
        // Not every platform checks this before it deletes the target
        if Files.isRegularFile(source) then
          Files.newInputStream(source).close()
        // Files.copy deletes a target link first, and the source may lead through it
        val from =
          if replacesLink then
            source.toRealPath()
          else
            source
        Files.copy(from, target, options*)

  end copyFile

  /**
    * Whether two paths of one file name the same folder entry, so that deleting one deletes both.
    * Hard links, and a link and its target, are separate entries.
    */
  private def isSameEntry(a: Path, b: Path): Boolean =
    def folder(p: Path): Path = p.toAbsolutePath.getParent.toRealPath()
    a.getFileName.toString.equalsIgnoreCase(b.getFileName.toString) && folder(a) == folder(b) &&
    Files.isSymbolicLink(a) == Files.isSymbolicLink(b)

  override def move(source: IOPath, target: IOPath, overwrite: Boolean): Unit =
    val sourcePath = toNioPath(source)
    val targetPath = toNioPath(target)
    val options    =
      if overwrite then
        Array(StandardCopyOption.REPLACE_EXISTING)
      else
        Array.empty[StandardCopyOption]

    createParentDirectories(target)

    try
      Files.move(sourcePath, targetPath, options*)
    catch
      case e: java.nio.file.NoSuchFileException if !Files.exists(sourcePath) =>
        throw FileErrors.toUni(e, source, forWrite = false)
      case e: java.nio.file.FileAlreadyExistsException =>
        throw FileErrors.toUni(e, target, forWrite = true)
      case _: java.nio.file.FileSystemException =>
        // Fallback to copy-and-delete for cross-filesystem moves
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

  override def tryLock(path: IOPath): Option[FileLock] = FileLocks.tryLock(path)(lockChannel)

  /** Locks with java.nio, which returns null when another process holds the lock */
  private def lockChannel(file: String): Option[() => Unit] =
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
      Some(() => channel.close())

  override def createTempFile(prefix: String, suffix: String, directory: Option[IOPath]): IOPath =
    val dir = directory.map(toNioPath).getOrElse(Paths.get(System.getProperty("java.io.tmpdir")))
    FileErrors.guard(fromNioPath(dir), forWrite = true, opensFile = false) {
      fromNioPath(Files.createTempFile(dir, prefix, suffix))
    }

  override def createTempDirectory(prefix: String, directory: Option[IOPath]): IOPath =
    val dir = directory.map(toNioPath).getOrElse(Paths.get(System.getProperty("java.io.tmpdir")))
    FileErrors.guard(fromNioPath(dir), forWrite = true, opensFile = false) {
      fromNioPath(Files.createTempDirectory(dir, prefix))
    }

  // Async operations (wrap sync operations in Future for JVM)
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
    FileErrors.guard(link, forWrite = true, opensFile = false) {
      Files.createSymbolicLink(toNioPath(link), toNioPath(target))
    }

  override def readSymlink(link: IOPath): IOPath =
    FileErrors.guard(link, opensFile = false) {
      fromNioPath(Files.readSymbolicLink(toNioPath(link)))
    }

  override private[uni] def realPath(path: IOPath): IOPath =
    FileErrors.guard(path, opensFile = false) {
      fromNioPath(toNioPath(path).toRealPath())
    }

  override private[uni] def isSameFile(a: IOPath, b: IOPath): Boolean =
    val (x, y) = (toNioPath(a), toNioPath(b))
    // Files.isSameFile fails for a missing file, or gives true if the paths are equal
    Files.exists(x) && Files.exists(y) &&
    FileErrors.guard(a, opensFile = false) {
      Files.isSameFile(x, y)
    }

  override def permissions(path: IOPath): PermSet =
    FileErrors.guard(path, opensFile = false) {
      posixPermsToPermSet(Files.getPosixFilePermissions(toNioPath(path)))
    }

  override def setPermissions(path: IOPath, permissions: PermSet): Unit =
    FileErrors.guard(path, forWrite = true, opensFile = false) {
      Files.setPosixFilePermissions(toNioPath(path), permSetToPosixPerms(permissions))
    }

  override def owner(path: IOPath): String =
    FileErrors.guard(path, opensFile = false) {
      Files.getOwner(toNioPath(path)).getName
    }

  override def group(path: IOPath): String =
    FileErrors.guard(path, opensFile = false) {
      Files.readAttributes(toNioPath(path), classOf[PosixFileAttributes]).group().getName
    }

  // PosixFilePermission ordinals map directly to bit positions: ordinal 0 = bit 8 (OWNER_READ)
  private def posixPermsToPermSet(perms: java.util.Set[PosixFilePermission]): PermSet =
    var bits = 0
    perms.forEach(p => bits |= (1 << (8 - p.ordinal())))
    PermSet(bits)

  private def permSetToPosixPerms(perms: PermSet): java.util.Set[PosixFilePermission] =
    val result = java.util.EnumSet.noneOf(classOf[PosixFilePermission])
    PosixFilePermission
      .values()
      .foreach { p =>
        if (perms.bits & (1 << (8 - p.ordinal()))) != 0 then
          result.add(p)
      }
    result

end FileSystemJvm

/**
  * JVM FileSystem initialization. This object ensures the JVM implementation is registered.
  */
object FileSystemInit:
  // Register JVM implementations
  FileSystem.setImplementation(FileSystemJvm)
  IOWatch.setImplementation(IOWatchJvm)

  /**
    * Ensures the FileSystem is initialized. Call this at application startup if needed.
    */
  def init(): Unit = ()

end FileSystemInit
