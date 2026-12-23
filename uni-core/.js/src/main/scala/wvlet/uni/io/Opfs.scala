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

import org.scalajs.dom
import wvlet.uni.rx.Cancelable
import wvlet.uni.rx.Rx

import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.js
import scala.scalajs.js.Dynamic.global as g
import scala.scalajs.js.typedarray.ArrayBuffer
import scala.scalajs.js.typedarray.Int8Array
import scala.scalajs.js.typedarray.byteArray2Int8Array
import scala.scalajs.js.typedarray.int8Array2ByteArray
import scala.util.Failure
import scala.util.Success

/**
  * Files in the browser's origin private file system (OPFS), which survive page reloads. Works on
  * pages and in workers, in secure contexts (HTTPS or localhost).
  *
  * Paths start at the private root, so `a/b.txt` and `/a/b.txt` name the same file. Operations are
  * asynchronous, and run each time the returned [[Rx]] runs. Writes create missing parent folders.
  *
  * Web Locks order the operations: concurrent appends from several tabs and workers keep all data,
  * and reading a file waits for a write of it in progress. Code that writes the same files without
  * this object isn't covered.
  *
  * In dedicated workers, [[openSync]] opens a file for synchronous reads and writes in place. While
  * it is open, other reads and writes of the file fail instead of waiting.
  *
  * A failed write keeps the previous content, or leaves no file if there was none. The first write
  * of a file goes to a hidden `.<name>.uni-new` file next to it, which gets the real name once it
  * is complete. If the page is closed before that, or the browser doesn't let the hidden file be
  * removed after a failed write, it remains until the next first write of the file or the deletion
  * of its folder. [[list]] leaves files with such names out, so don't use them for your own. The
  * browser may evict files when space runs low, unless `navigator.storage.persist()` was granted.
  */
object Opfs:
  private given ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.queue

  /**
    * Reads and writes share this lock; deletes hold it alone, so nothing vanishes under them. Lock
    * names are shared with tabs running other Uni versions: renaming one lets old and new code
    * write a file at once.
    */
  private val TreeLock = "wvlet.uni.io.opfs"

  /** The last delay between attempts to remove a locked file. The delays double from 1. */
  private val MaxRemoveDelayMillis = 512

  /** The end of the name of a file whose first write is in progress, or was cut off */
  private val NewFileSuffix = ".uni-new"

  /** File systems limit a name to 255 bytes, so a longer name than this gets no hidden file */
  private val MaxNameBytes = 200

  private def isNewFile(handle: js.Dynamic): Boolean =
    val name = handle.name.asInstanceOf[String]
    !isFolder(handle) && name.startsWith(".") && name.endsWith(NewFileSuffix)

  /** True if this browser context can read and write the origin private file system */
  def isSupported: Boolean = missingFeature.orElse(missingWritable).isEmpty

  /** True in a dedicated worker whose browser supports [[openSync]] */
  def isSyncSupported: Boolean = missingFeature.orElse(missingSync).isEmpty

  // ------------------------------------------------------------
  // Read
  // ------------------------------------------------------------

  /** Reads the file as UTF-8 text. Fails with [[NoSuchFileException]] if it doesn't exist. */
  def readString(path: IOPath): Rx[String] = readBytes(path).map(b =>
    String(b, StandardCharsets.UTF_8)
  )

  def readString(path: String): Rx[String] = readString(IOPath.parse(path))

  /** Reads the whole file. Fails with [[NoSuchFileException]] if it doesn't exist. */
  def readBytes(path: IOPath): Rx[Array[Byte]] =
    runReading(path) { p =>
      withOpenLock(p, "shared")(openFile(p).flatMap(f => bytesOf(f)))
    }

  def readBytes(path: String): Rx[Array[Byte]] = readBytes(IOPath.parse(path))

  /** Reads `length` bytes starting at `offset` (fewer at the end of the file) */
  def readRange(path: IOPath, offset: Long, length: Long): Rx[Array[Byte]] =
    runReading(path) { p =>
      if offset < 0 || length < 0 then
        throw IllegalArgumentException(s"Invalid range: offset=${offset}, length=${length}")
      withOpenLock(p, "shared") {
        openFile(p).flatMap { f =>
          val total = f.size.toLong
          val start = math.min(offset, total)
          val end   = start + math.min(length, total - start)
          bytesOf(f.slice(start.toDouble, end.toDouble))
        }
      }
    }

  def readRange(path: String, offset: Long, length: Long): Rx[Array[Byte]] = readRange(
    IOPath.parse(path),
    offset,
    length
  )

  /**
    * The file as a browser `File`, whose content is read only when asked for. Reading it after the
    * file was rewritten or deleted fails in Chromium. If the file is changed in place by
    * [[openSync]], reading it may return old and new bytes mixed, without an error.
    */
  def file(path: IOPath): Rx[dom.File] =
    runReading(path) { p =>
      withOpenLock(p, "shared")(openFile(p))
    }

  def file(path: String): Rx[dom.File] = file(IOPath.parse(path))

  // ------------------------------------------------------------
  // Write
  // ------------------------------------------------------------

  def writeString(path: IOPath, content: String, mode: WriteMode = WriteMode.Create): Rx[Unit] =
    writeBytes(path, content.getBytes(StandardCharsets.UTF_8), mode)

  def writeString(path: String, content: String, mode: WriteMode): Rx[Unit] = writeString(
    IOPath.parse(path),
    content,
    mode
  )

  def writeString(path: String, content: String): Rx[Unit] = writeString(
    IOPath.parse(path),
    content
  )

  /**
    * Writes the file. Other readers see the new content once the write completes. Don't modify
    * `content` before then. Fails with [[FileAlreadyExistsException]] if the mode is `CreateNew`
    * and the file exists.
    */
  def writeBytes(path: IOPath, content: Array[Byte], mode: WriteMode = WriteMode.Create): Rx[Unit] =
    run(path, missingWritable) { p =>
      withFileLock(p, "exclusive") {
        withOpenLock(p, "exclusive")(write(p, content, mode))
      }
    }

  def writeBytes(path: String, content: Array[Byte], mode: WriteMode): Rx[Unit] = writeBytes(
    IOPath.parse(path),
    content,
    mode
  )

  def writeBytes(path: String, content: Array[Byte]): Rx[Unit] = writeBytes(
    IOPath.parse(path),
    content
  )

  def appendString(path: IOPath, content: String): Rx[Unit] = writeString(
    path,
    content,
    WriteMode.Append
  )

  def appendString(path: String, content: String): Rx[Unit] = appendString(
    IOPath.parse(path),
    content
  )

  def appendBytes(path: IOPath, content: Array[Byte]): Rx[Unit] = writeBytes(
    path,
    content,
    WriteMode.Append
  )

  def appendBytes(path: String, content: Array[Byte]): Rx[Unit] = appendBytes(
    IOPath.parse(path),
    content
  )

  // ------------------------------------------------------------
  // List, info, delete
  // ------------------------------------------------------------

  /**
    * Files and folders under the folder, as absolute paths. Empty if there is no such folder. A
    * file whose first write is still in progress is left out.
    */
  def list(path: IOPath, options: ListOptions = ListOptions.default): Rx[Seq[IOPath]] =
    run(path) { p =>
      withLock(TreeLock, "shared") {
        val maxDepth =
          if options.recursive then
            options.maxDepth.getOrElse(Int.MaxValue)
          else
            1
        val glob                     = options.glob.map(ListOptions.globToRegex)
        val exts                     = options.extensions.map(_.toLowerCase).toSet
        def keep(x: IOPath): Boolean =
          (options.includeHidden || !x.fileName.startsWith(".")) &&
            glob.forall(r => r.matches(x.path) || r.matches(x.fileName)) &&
            (exts.isEmpty || exts.contains(x.extension.toLowerCase))

        def walk(dir: js.Dynamic, at: IOPath, depth: Int): Future[Seq[IOPath]] =
          if depth > maxDepth then
            Future.successful(Seq.empty)
          else
            entries(dir).flatMap { all =>
              val children = all.filterNot(isNewFile)
              children.foldLeft(Future.successful(Seq.empty[IOPath])) { (acc, child) =>
                acc.flatMap { found =>
                  // Built from segments, so a name is never parsed as a path
                  val x = IOPath(at.segments :+ child.name.asInstanceOf[String], isAbsolute = true)
                  val self =
                    if keep(x) then
                      Seq(x)
                    else
                      Seq.empty
                  if isFolder(child) then
                    walk(child, x, depth + 1).map(found ++ self ++ _)
                  else
                    Future.successful(found ++ self)
                }
              }
            }
        find(p).flatMap {
          case Some(dir) if isFolder(dir) =>
            walk(dir, p, 1).map(_.sortBy(_.path))
          case _ =>
            Future.successful(Seq.empty)
        }
      }
    }

  def list(path: String, options: ListOptions): Rx[Seq[IOPath]] = list(IOPath.parse(path), options)
  def list(path: String): Rx[Seq[IOPath]]                       = list(IOPath.parse(path))

  /** The size and type of a file or folder. The type is `NotFound` if there is none. */
  def info(path: IOPath): Rx[FileInfo] =
    runReading(path) { p =>
      val isHidden = p.fileName.startsWith(".")
      find(p).flatMap {
        case None =>
          Future.successful(FileInfo.notFound(p))
        case Some(dir) if isFolder(dir) =>
          Future.successful(
            FileInfo(p, FileType.Directory, size = 0L, lastModified = None, isHidden = isHidden)
          )
        case Some(handle) =>
          await[dom.File](handle.getFile()).map { f =>
            FileInfo(
              p,
              FileType.File,
              size = f.size.toLong,
              lastModified = Some(Instant.ofEpochMilli(f.lastModified.toLong)),
              isHidden = isHidden
            )
          }
      }
    }

  def info(path: String): Rx[FileInfo] = info(IOPath.parse(path))

  def exists(path: IOPath): Rx[Boolean] = runReading(path)(p => find(p).map(_.isDefined))
  def exists(path: String): Rx[Boolean] = exists(IOPath.parse(path))

  /** Deletes a file or an empty folder. Returns false if there is none. */
  def delete(path: IOPath): Rx[Boolean] = run(path)(p => remove(p, recursive = false))
  def delete(path: String): Rx[Boolean] = delete(IOPath.parse(path))

  /**
    * Deletes a file, or a folder with everything in it. Returns false if there is none. If this
    * fails, part of the folder may already be deleted.
    */
  def deleteRecursively(path: IOPath): Rx[Boolean] = run(path)(p => remove(p, recursive = true))
  def deleteRecursively(path: String): Rx[Boolean] = deleteRecursively(IOPath.parse(path))

  // ------------------------------------------------------------
  // Synchronous access
  // ------------------------------------------------------------

  /**
    * Opens the file for synchronous reads and writes in place, creating it if needed. Works only in
    * dedicated workers (see [[isSyncSupported]]). Fails with [[IOOperationException]] if the file
    * is already open. Close the returned file after use; a worker that ends releases its files.
    */
  def openSync(path: IOPath): Rx[OpfsFile] = opening(path, readOnly = false)
  def openSync(path: String): Rx[OpfsFile] = openSync(IOPath.parse(path))

  /**
    * Opens the file for synchronous reads. Works only in dedicated workers. Fails with
    * [[NoSuchFileException]] if the file doesn't exist. Chromium lets several workers open the same
    * file this way; other browsers allow one.
    */
  def openSyncForRead(path: IOPath): Rx[OpfsFile] = opening(path, readOnly = true)
  def openSyncForRead(path: String): Rx[OpfsFile] = openSyncForRead(IOPath.parse(path))

  // ------------------------------------------------------------
  // Implementation
  // ------------------------------------------------------------

  private def isFunction(v: js.Any): Boolean = js.typeOf(v) == "function"

  private def missingFeature: Option[String] =
    def isMissing(v: js.Any): Boolean = js.isUndefined(v) || v == null
    if js.typeOf(g.navigator) == "undefined" then
      Some("navigator")
    else if isMissing(g.navigator.storage) || !isFunction(g.navigator.storage.getDirectory) then
      Some("navigator.storage.getDirectory (it needs a secure context)")
    else if isMissing(g.navigator.locks) then
      Some("navigator.locks")
    else
      None

  private def missingMethod(name: String): Option[String] =
    if js.typeOf(g.FileSystemFileHandle) == "undefined" ||
      !isFunction(g.FileSystemFileHandle.prototype.selectDynamic(name))
    then
      Some(s"FileSystemFileHandle.${name}")
    else
      None

  private def missingWritable: Option[String] = missingMethod("createWritable")

  private def missingSync: Option[String] = missingMethod("createSyncAccessHandle").map(m =>
    s"${m} (it needs a dedicated worker)"
  )

  /** Runs `body` on the resolved path each time the Rx runs */
  private def run[A](path: IOPath, missing: => Option[String] = None)(
      body: IOPath => Future[A]
  ): Rx[A] = start(path, missing)(body)(f => Rx.future(f))

  private def start[A](path: IOPath, missing: => Option[String])(
      body: IOPath => Future[A]
  )(toRx: Future[A] => Rx[A]): Rx[A] = Rx
    .single(())
    .flatMap { _ =>
      missingFeature
        .orElse(missing)
        .foreach { feature =>
          throw UnsupportedOperationException(
            s"The origin private file system is not available: ${feature} is missing"
          )
        }
      val p = resolve(path)
      toRx(
        Future
          .unit
          .flatMap(_ => body(p))
          .transform {
            case Failure(e) =>
              Failure(translate(p, e))
            case ok =>
              ok
          }
      )
    }

  private def opening(path: IOPath, readOnly: Boolean): Rx[OpfsFile] =
    start(path, missingSync) { p =>
      val mode =
        if readOnly then
          "shared"
        else
          "exclusive"
      withFileLock(p, mode)(openHandle(p, readOnly, mode))
    } { opened =>
      Rx.AsyncOp[OpfsFile](
        deliver =>
          opened.onComplete { r =>
            // Nobody else can close a file that was opened after the run was cancelled
            if !deliver(r) then
              r.foreach(_.close())
          }
          Cancelable.empty
        ,
        s"Opfs.openSync(${path})"
      )
    }

  /** Like [[run]], but waits for writes of the file, so it never sees one in progress */
  private def runReading[A](path: IOPath)(body: IOPath => Future[A]): Rx[A] =
    run(path) { p =>
      withFileLock(p, "shared")(body(p))
    }

  /** The absolute path without `.` and `..`, which also names the lock */
  private def resolve(path: IOPath): IOPath =
    if path.segments.headOption.exists(s => s.startsWith("//") || s.slice(1, 2) == ":") then
      throw IllegalArgumentException(s"Drive and UNC paths are not supported: ${path}")
    val segments =
      path
        .segments
        .foldLeft(Seq.empty[String]) {
          case (acc, ".") =>
            acc
          case (acc, "..") =>
            if acc.isEmpty then
              throw IllegalArgumentException(
                s"Path is outside the origin private file system: ${path}"
              )
            acc.init
          case (acc, s) =>
            acc :+ s
        }
    IOPath(segments, isAbsolute = true)

  private def await[A](promise: js.Any): Future[A] = promise.asInstanceOf[js.Promise[A]].toFuture

  private def errorName(e: Throwable): String =
    e match
      case js.JavaScriptException(error) if error != null && !js.isUndefined(error) =>
        s"${error.asInstanceOf[js.Dynamic].name}"
      case _ =>
        ""

  private[io] def translate(path: IOPath, e: Throwable): Throwable =
    e match
      case js.JavaScriptException(_) =>
        val translated =
          errorName(e) match
            case "NotFoundError" =>
              NoSuchFileException(s"File not found: ${path}", e)
            case "TypeMismatchError" =>
              IOOperationException(
                s"A file is in place of a folder, or a folder of a file: ${path}",
                FileErrorCode.NotDirectory,
                e
              )
            case "NoModificationAllowedError" =>
              IOOperationException(s"${path}, or a file in it, is open elsewhere", cause = e)
            case "InvalidModificationError" =>
              IOOperationException(s"Directory not empty: ${path}", FileErrorCode.NotEmpty, e)
            case _ =>
              IOOperationException(s"Failed to access ${path}: ${e.getMessage}", cause = e)
        translated
      case _ =>
        e

  private def isFolder(handle: js.Dynamic): Boolean =
    handle.kind.asInstanceOf[String] == "directory"

  private def root: Future[js.Dynamic] = await(g.navigator.storage.getDirectory())

  /** The folder of these segments, creating missing ones if `create` is set */
  private def folder(segments: Seq[String], create: Boolean): Future[js.Dynamic] =
    segments.foldLeft(root) { (dir, name) =>
      dir.flatMap(d =>
        await[js.Dynamic](d.getDirectoryHandle(name, js.Dynamic.literal(create = create)))
      )
    }

  /** None if `f` fails because the entry, or a folder above it, doesn't exist */
  private def optional[A](f: Future[A]): Future[Option[A]] = f
    .map(Option(_))
    .recover {
      case e if errorName(e) == "NotFoundError" =>
        None
    }

  /** The file or folder handle at the path */
  private def find(path: IOPath): Future[Option[js.Dynamic]] =
    if path.segments.isEmpty then
      root.map(Some(_))
    else
      folder(path.segments.init, create = false)
        .flatMap { dir =>
          await[js.Dynamic](dir.getFileHandle(path.fileName)).recoverWith {
            case e if errorName(e) == "TypeMismatchError" =>
              await[js.Dynamic](dir.getDirectoryHandle(path.fileName))
          }
        }
        .map(Some(_))
        .recover {
          // TypeMismatchError: a file is in place of a parent folder
          case e if errorName(e) == "NotFoundError" || errorName(e) == "TypeMismatchError" =>
            None
        }

  private def openFile(path: IOPath): Future[dom.File] = find(path).flatMap {
    case Some(handle) if isFolder(handle) =>
      throw IOOperationException(s"Cannot read directory: ${path}", FileErrorCode.IsDirectory)
    case Some(handle) =>
      await[dom.File](handle.getFile())
    case None =>
      throw NoSuchFileException(s"File not found: ${path}")
  }

  private def bytesOf(blob: dom.Blob): Future[Array[Byte]] = await[ArrayBuffer](blob.arrayBuffer())
    .map(b => int8Array2ByteArray(Int8Array(b)))

  private def entries(dir: js.Dynamic): Future[Seq[js.Dynamic]] =
    val it                                                     = dir.values()
    def loop(acc: Vector[js.Dynamic]): Future[Seq[js.Dynamic]] = await[js.Dynamic](it.next())
      .flatMap { r =>
        if r.done.asInstanceOf[Boolean] then
          Future.successful(acc)
        else
          loop(acc :+ r.value)
      }
    loop(Vector.empty)

  private def withLock[A](name: String, mode: String)(body: => Future[A]): Future[A] =
    import scala.scalajs.js.JSConverters.*
    // The lock is held until this promise settles. The body's result goes through it as a
    // Success or Failure, so Scala exceptions come back unchanged
    val callback: js.Function1[js.Any, js.Promise[js.Any]] =
      _ =>
        Future.unit.flatMap(_ => body).transform(r => Success(r.asInstanceOf[js.Any])).toJSPromise
    await[js.Any](g.navigator.locks.request(name, js.Dynamic.literal(mode = mode), callback))
      .flatMap(r => Future.fromTry(r.asInstanceOf[scala.util.Try[A]]))

  private def withFileLock[A](path: IOPath, mode: String)(body: => Future[A]): Future[A] =
    withLock(TreeLock, "shared") {
      withLock(s"${TreeLock}:${path.path}", mode)(body)
    }

  private[io] class HeldLock(val release: () => Unit, val released: Future[Unit])

  /**
    * Takes the lock that says whether a file is open for synchronous access, and keeps it until
    * released. It is only tried and never waited for: a file may stay open for long, and a worker
    * waiting for its own file would never finish. Take it inside [[withFileLock]].
    */
  private def holdOpenLock(path: IOPath, mode: String): Future[HeldLock] =
    import scala.scalajs.js.JSConverters.*
    val acquired                                             = Promise[Boolean]()
    val done                                                 = Promise[Unit]()
    val callback: js.Function1[js.Dynamic, js.Promise[Unit]] =
      lock =>
        acquired.trySuccess(lock != null)
        if lock == null then
          js.Promise.resolve[Unit](())
        else
          done.future.toJSPromise
    val request = await[Any](
      g.navigator
        .locks
        .request(
          s"${TreeLock}.open:${path.path}",
          js.Dynamic.literal(mode = mode, ifAvailable = true),
          callback
        )
    ).map(_ => ())
    request.failed.foreach(e => acquired.tryFailure(e))
    acquired
      .future
      .map { ok =>
        if !ok then
          throw IOOperationException(s"File is open for synchronous access: ${path}")
        HeldLock(() => done.trySuccess(()), request)
      }

  private def withOpenLock[A](path: IOPath, mode: String)(body: => Future[A]): Future[A] =
    holdOpenLock(path, mode).flatMap { lock =>
      Future
        .unit
        .flatMap(_ => body)
        .transformWith { r =>
          lock.release()
          lock.released.transform(_ => r)
        }
    }

  private def openHandle(path: IOPath, readOnly: Boolean, mode: String): Future[OpfsFile] =
    holdOpenLock(path, mode).flatMap { lock =>
      def open: Future[js.Dynamic] =
        if readOnly then
          find(path).flatMap {
            case Some(handle) if isFolder(handle) =>
              throw IOOperationException(
                s"Cannot read directory: ${path}",
                FileErrorCode.IsDirectory
              )
            case Some(handle) =>
              openHandle(handle, js.Dynamic.literal(mode = "read-only"))
            case None =>
              throw NoSuchFileException(s"File not found: ${path}")
          }
        else
          withFileHandle(path, WriteMode.Create)((file, _) =>
            openHandle(file, js.Dynamic.literal())
          )
      // flatMap, so that an exception thrown by open releases the lock too
      Future
        .unit
        .flatMap(_ => open)
        .map(handle => OpfsFile(path, readOnly, handle, lock))
        .recoverWith { case e =>
          lock.release()
          lock.released.transformWith(_ => Future.failed(e))
        }
    }

  private def openHandle(file: js.Dynamic, options: js.Any): Future[js.Dynamic] = await[js.Dynamic](
    file.createSyncAccessHandle(options)
  ).flatMap { handle =>
    if js.typeOf(handle.getSize()) == "number" then
      Future.successful(handle)
    else
      // Chromium before 108 has a handle whose getSize, flush, and close return promises
      await[Any](js.Promise.resolve[Any](handle.close())).transformWith { _ =>
        Future.failed(
          UnsupportedOperationException(
            "Synchronous access is not available: this browser's handles are asynchronous"
          )
        )
      }
  }

  private def write(path: IOPath, content: Array[Byte], mode: WriteMode): Future[Unit] =
    withFileHandle(path, mode, atomic = true) { (handle, isNew) =>
      // The hidden file of an interrupted write has old content, so a first write never appends
      writeTo(handle, content, append = mode == WriteMode.Append && !isNew)
    }

  /**
    * Runs `body` on the file, creating it if needed, and tells it whether the file is new. If
    * `body` fails, a created file is removed. With `atomic`, a new file appears under its name only
    * after `body` completes.
    */
  private def withFileHandle[A](path: IOPath, mode: WriteMode, atomic: Boolean = false)(
      body: (js.Dynamic, Boolean) => Future[A]
  ): Future[A] =
    if path.segments.isEmpty then
      throw IOOperationException(s"Cannot write to a directory: ${path}", FileErrorCode.IsDirectory)
    val name    = path.fileName
    val newName =
      if atomic && missingMethod("move").isEmpty &&
        name.getBytes(StandardCharsets.UTF_8).length <= MaxNameBytes
      then
        s".${name}${NewFileSuffix}"
      else
        name
    for
      dir      <- folder(path.segments.init, create = true)
      existing <- optional(await[js.Dynamic](dir.getFileHandle(name)))
      _ = existing.foreach { _ =>
        if mode == WriteMode.CreateNew then
          throw FileAlreadyExistsException(s"File already exists: ${path}")
      }
      handle <-
        existing match
          case Some(h) =>
            Future.successful(h)
          case None =>
            await[js.Dynamic](dir.getFileHandle(newName, js.Dynamic.literal(create = true)))
      written =
        if existing.isEmpty && newName != name then
          // Safari's move has no form without the folder
          body(handle, true).flatMap(r =>
            retryLocked(await[Any](handle.move(dir, name))).map(_ => r)
          )
        else
          body(handle, existing.isEmpty)
      result <- written.recoverWith { case e =>
        // Creating the handle has already made an empty file
        val cleanup =
          if existing.isEmpty then
            retryLocked(await[Unit](dir.removeEntry(newName)))
          else
            Future.unit
        cleanup.transformWith {
          case Failure(left) if errorName(left) != "NotFoundError" =>
            val reported = translate(path, e)
            reported.addSuppressed(translate(path, left))
            Future.failed(reported)
          case _ =>
            Future.failed(e)
        }
      }
    yield result
    end for

  end withFileHandle

  /**
    * Removes or renames a file whose writable was just aborted or closed. In Chromium the lock of
    * the writable can outlive `abort()`, and the file can't be changed until it is gone, so this
    * retries for about a second.
    */
  private def retryLocked[A](op: => Future[A], delayMillis: Int = 1): Future[A] = op.recoverWith {
    case e if errorName(e) == "NoModificationAllowedError" && delayMillis <= MaxRemoveDelayMillis =>
      val waited = Promise[Unit]()
      js.timers.setTimeout(delayMillis.toDouble)(waited.success(()))
      waited.future.flatMap(_ => retryLocked(op, delayMillis * 2))
  }

  private def writeTo(handle: js.Dynamic, content: Array[Byte], append: Boolean): Future[Unit] =
    for
      offset <-
        if append then
          await[dom.File](handle.getFile()).map(_.size)
        else
          Future.successful(0.0)
      out <- await[js.Dynamic](handle.createWritable(js.Dynamic.literal(keepExistingData = append)))
      _   <-
        val written =
          for
            _ <- await[Unit](out.seek(offset))
            _ <- await[Unit](out.write(byteArray2Int8Array(content)))
            _ <- await[Unit](out.close())
          yield ()
        written.recoverWith { case e =>
          // Discards the new content. Fails if the stream has already failed
          await[Unit](out.abort()).transformWith(_ => Future.failed(e))
        }
    yield ()

  end writeTo

  private def remove(path: IOPath, recursive: Boolean): Future[Boolean] =
    if path.segments.isEmpty then
      throw IOOperationException("Cannot delete the root of the origin private file system")
    withLock(TreeLock, "exclusive") {
      find(path).flatMap {
        case None =>
          Future.successful(false)
        case Some(handle) =>
          for
            // Files left by an interrupted first write aren't listed, so they don't fill the folder
            all <-
              if recursive || !isFolder(handle) then
                Future.successful(recursive)
              else
                entries(handle).map(_.forall(isNewFile))
            dir <- folder(path.segments.init, create = false)
            _   <- await[Unit](dir.removeEntry(path.fileName, js.Dynamic.literal(recursive = all)))
          yield true
      }
    }

end Opfs
