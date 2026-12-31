# FileSystem

The `IO` object reads, writes, lists, and inspects files with one API on the JVM, Scala Native, and
Scala.js (Node.js and browsers). Use it when shared code needs file access on more than one platform.

```scala
import wvlet.uni.io.IO

// Read and write files. Pass paths as plain strings
val content = IO.readString("config.json")
IO.writeString("output.txt", "hello")

// Use IO.path(...) to build an IOPath for composition or to inspect parts
val path = IO.path("/home/user") / "documents" / "file.txt"
println(path.fileName)   // "file.txt"
println(path.extension)  // "txt"
```

## Paths

Most `IO` operations take paths as plain `String` values. Call `IO.path(...)` to get an `IOPath`
when you need to join paths with `/`, read parts such as `fileName` and `parent`, or call
`normalize` and `relativeTo`. The `directory` parameter of [`createTempFile`](#temporary-files)
also takes an `IOPath`.

```scala reset
import wvlet.uni.io.IO

// From string
val path = IO.path("/home/user/file.txt")

// Join segments
val joined = IO.path("home", "user", "file.txt")

// Using / operator
val composed = IO.path("/home") / "user" / "file.txt"

// Well-known directories
val cwd  = IO.currentDirectory
val home = IO.homeDirectory
val tmp  = IO.tempDirectory
```

```scala reset
val path = IO.path("/home/user/project/README.md")

path.fileName    // "README.md"
path.baseName    // "README"
path.extension   // "md"
path.isAbsolute  // true
path.segments    // Seq("home", "user", "project", "README.md")
path.parent      // Some(IO.path("/home/user/project"))
```

```scala
// Normalize . and ..
IO.path("/home/user/../admin/./config").normalize
// IO.path("/home/admin/config")

// Relative path
val base = IO.path("/home/user")
val file = IO.path("/home/user/project/src/Main.scala")
file.relativeTo(base)  // IO.path("project/src/Main.scala")

// POSIX format (always forward slashes)
path.posixPath  // "/home/user/project/README.md"
```

## Reading and writing files

```scala
import wvlet.uni.io.IO

// Read as string (UTF-8)
val text: String = IO.readString("data.txt")

// Read as bytes
val bytes: Array[Byte] = IO.readBytes("data.txt")

// Read line by line
val lines: Seq[String] = IO.readLines("data.txt")
```

```scala
import wvlet.uni.io.{IO, WriteMode}

// Create or overwrite (default)
IO.writeString("output.txt", "hello world")

// Create new file, fail if exists
IO.writeString("output.txt", "content", WriteMode.CreateNew)

// Append to file
IO.writeString("output.txt", "more content", WriteMode.Append)

// Write bytes
IO.writeBytes("output.bin", Array[Byte](1, 2, 3))

// Append shorthand
IO.appendString("output.txt", "\nnew line")
```

### Durable and atomic writes

To make a file survive crashes and concurrent writers, combine these operations:

```scala
import wvlet.uni.io.{IO, WriteMode, WriteOptions}

val dir = IO.path("data/log")
val tmp = dir / "00000042.tmp"

// 1. Write the payload and fsync it before returning
IO.writeBytes(tmp, payload, WriteOptions.default.withMode(WriteMode.CreateNew).withSync(true))

// 2. Publish it under its final name only if the name is free
if IO.moveIfAbsent(tmp, dir / "00000042.log") then
  // 3. Make the new name itself durable
  IO.syncDirectory(dir)
else
  // Another writer already owns this name
  IO.delete(tmp)
```

- `WriteOptions.withSync(true)` flushes the data to the storage device before the write returns.
- `moveIfAbsent(source, target)` succeeds for exactly one of several concurrent callers. Both paths
  must be on the same file system.
- `atomicReplace(source, target)` replaces an existing file in one step. Readers never see a partial
  file. Use it for pointer or manifest files.
- `syncDirectory(dir)` makes created, renamed, or deleted names in `dir` durable. It does nothing on
  Windows.

`move` falls back to copy and delete across file systems. If other processes may touch the target,
use `moveIfAbsent` or `atomicReplace`.

### File handles

To keep a file open for appends and positional reads, such as an append-only log, call
`IO.openFile`. It returns a `FileHandle`:

```scala
import wvlet.uni.control.Control
import wvlet.uni.io.{IO, OpenMode, OpenOptions}

Control.withResource(IO.openFile("data/log/segment-0001.log")) { log =>
  val pos = log.append(record)      // returns the position the record starts at
  log.datasync()                    // fdatasync: the record and the new file size are durable

  val header = log.read(0L, 16)      // positional read (pread)
  log.truncate(validLength)          // drop a torn record at the end
}
```

- `OpenOptions.default` opens for reading and writing. It creates the file if it is missing.
- `withMode(OpenMode.CreateNew)` fails if the file exists. `OpenMode.Truncate` empties the file.
- `OpenOptions.readOnly` opens an existing file for reading only.
- `datasync()` forces the data and the file size to disk. `sync()` also forces the other metadata.
- A handle is not thread-safe. Use one writing handle per file, and don't let other handles or
  processes write to the file while it is open: `append` keeps the end of the file in the handle
  instead of asking the OS on each call.

#### Preallocated logs

A write that grows the file makes `datasync()` also commit the new size, so it costs about as much
as `sync()`. For a log that syncs every commit, reserve the space first with `preallocate(size)`.
Writes inside the reserved region don't change the size, and `datasync()` only flushes the data:

```scala
Control.withResource(IO.openFile("data/log/segment-0002.log")) { log =>
  log.preallocate(64L * 1024 * 1024) // reserve 64 MiB, which reads as zeros
  log.datasync()                      // once, so the first commit doesn't flush the zeros
  log.write(offset, record)           // write at an offset you track
  log.datasync()
}
```

After `preallocate`, the file size no longer marks the end of the data. Track the write offset
yourself, and when you reopen the file, find the end of the valid records by their framing and
checksum, such as a length and a `CRC32` per record. `append` writes after the reserved region.

`preallocate` writes zeros over the new region on every platform, once per call. Growing the size
alone (`setLength`, `ftruncate`) leaves a sparse file, and Linux `posix_fallocate` leaves unwritten
extents: the first write to each block still makes `datasync()` commit file-system metadata.

### File locks

To keep a second process from using the same folder, such as a store with one writer, take a lock
on a file in the folder with `IO.tryLock`. It returns `None` without waiting when the lock is held:

```scala
import wvlet.uni.control.Control
import wvlet.uni.io.IO
import wvlet.uni.log.LogSupport

object Store extends LogSupport:
  def open(dir: String): Unit =
    IO.tryLock(s"${dir}/LOCK") match
      case Some(lock) =>
        Control.withResource(lock) { _ =>
          info(s"Opened ${dir}")
        }
      case None =>
        warn(s"${dir} is open in this or another process")
```

- `tryLock` creates the lock file and missing parent folders. Closing the `FileLock` releases the
  lock and keeps the file.
- A second `tryLock` on a held file returns `None`, whether this process or another one holds it.
- The JVM and Scala Native take the same OS lock, so a JVM process and a native process exclude
  each other. The lock is released when the process exits, including after a crash.
- The lock only stops other `tryLock` calls on Linux and macOS. Reads and writes of the file still
  work. Windows also blocks other processes from reading or writing the locked file.
- Don't open the lock file through `openFile` or other APIs in the same process. On Linux and
  macOS, closing that file releases the lock.
- Scala.js throws `UnsupportedOperationException`, because Node.js has no file lock API.

### Checksums

`CRC32` computes the gzip and zip checksum. For data that arrives in pieces, update a `CRC32()` with
each piece. The result equals `CRC32.compute` on the whole data:

```scala
import wvlet.uni.io.CRC32

val crc = CRC32()
crc.update(header)
crc.update(block, 0, blockLength)
val checksum: Int = crc.value
```

### Errors

Each failure throws the same exception on every platform. The exceptions are in `wvlet.uni.io` and
extend `java.io.IOException`, so shared code can catch them without `java.nio.file` types.

| Failure | Exception |
|---------|-----------|
| The path doesn't exist | `NoSuchFileException` |
| The target exists (`WriteMode.CreateNew`, `copy`/`move` without overwrite, `createDirectory` over a file) | `FileAlreadyExistsException` |
| Anything else | `IOOperationException`, with a `FileErrorCode` in `code` |

`FileErrorCode` has the values `NotDirectory`, `IsDirectory`, `NotEmpty`, `PermissionDenied`, and
`Other`. Branch on the code, not on the message. The message differs by platform:

```scala
import wvlet.uni.io.{FileErrorCode, FileSystem, IOOperationException, IOPath, NoSuchFileException}
import wvlet.uni.log.LogSupport

object Cleanup extends LogSupport:
  def readIfPresent(path: IOPath): Option[String] =
    try Some(FileSystem.readString(path))
    catch
      case _: NoSuchFileException => None

  def removeIfEmpty(dir: IOPath): Boolean =
    try FileSystem.delete(dir)
    catch
      case e: IOOperationException if e.code == FileErrorCode.NotEmpty =>
        info(s"Keeping ${dir}: it still has files")
        false
```

A missing path is not an error for checks and deletes. `exists` returns false, `info` returns
`FileInfo.notFound`, `list` and `listInfo` return an empty list, and `delete` returns false.

## Directory operations

### Listing files

```scala
import wvlet.uni.io.{IO, ListOptions}

// List immediate children
val files = IO.list("src")

// Recursive listing
val allFiles = IO.list("src", ListOptions().withRecursive(true))

// Filter by glob pattern
val testFiles = IO.list("src",
  ListOptions()
    .withRecursive(true)
    .withGlob("**/*Test.scala")
)
```

`ListOptions` also has `withExtensions`, `withMaxDepth`, and `withIncludeHidden`.

If the path is a symbolic link to a folder, `list` returns that folder's entries under the link's path.
A recursive listing includes the links and Windows junctions it finds, but not the contents of the folders they point to.

### Creating, deleting, copying, and moving

```scala
import wvlet.uni.io.{IO, CopyOptions}

// Create directory (including parents)
IO.createDirectory("a/b/c")

// Delete recursively
IO.deleteRecursively("build")

// Delete if exists (no error if missing)
IO.deleteIfExists("maybe.txt")

// Copy
IO.copy("src.txt", "dst.txt")
IO.copy("srcDir", "dstDir",
  CopyOptions().withOverwrite(true).withPreserveAttributes(true)
)

// Move / rename
IO.move("old.txt", "new.txt", overwrite = true)
```

`copy` follows links: a copied folder holds the files that links and Windows junctions point to, and no links.
It fails with an `IOOperationException` if a link leads back to a folder that contains it, or if it would copy files of the target, such as when the target is inside the source.
Files copied before the failure stay in the target.
With `overwrite`, a file copied onto itself, also through a link, keeps its content.

A file copied onto a symbolic link with `overwrite` replaces the link. The file that the link points to stays unchanged.
Without `overwrite`, copying a file onto a link fails with a `FileAlreadyExistsException`, also when the link points to nothing. So does `move`.
A folder copy doesn't replace a link to a folder in the target. It writes into the linked folder.
Writes such as `writeString` follow the link instead.

`move` onto a folder that isn't empty copies the files and then deletes the source.
It fails with an `IOOperationException` before it deletes the source if a folder of the target leads back into the source.

### Watching a folder

```scala
import wvlet.uni.io.{IO, IOWatcher, WatchOptions}
import wvlet.uni.log.LogSupport

object SourceWatch extends LogSupport:
  // Call close() on the result to stop watching
  def start(): IOWatcher =
    IO.watch("src", WatchOptions().withRecursive(true)) { event =>
      info(s"${event.eventType}: ${event.path}")
    }
```

A recursive watch follows the same rule for links as a recursive listing.
It reports the links and Windows junctions it finds, but not changes in the folders they point to. To see those changes, watch the linked folder as well.
If the watched path itself is a link to a folder, that folder is watched, and the events have paths under the link.
Watching isn't available in browsers, and recursive watches on Node.js need macOS or Windows.

### Temporary files

```scala
// Temporary file
val tmpFile = IO.createTempFile(prefix = "data", suffix = ".json")

// Temporary directory
val tmpDir = IO.createTempDirectory(prefix = "work")

// In a specific directory
val custom = IO.createTempFile(
  prefix = "report",
  suffix = ".csv",
  directory = Some(IO.path("output"))
)
```

## File metadata

```scala reset
import wvlet.uni.io.{IO, FileType}

val info = IO.info("README.md")

info.fileType      // FileType.File
info.size          // file size in bytes
info.lastModified  // Option[Instant]
info.isDirectory   // false

// Existence checks
IO.exists("README.md")       // true
IO.isDirectory("src")        // true
```

To read the metadata of every file in a folder, use `listInfo`. It reads the folder once and each
child's attributes once, so it is about ten times faster than calling `info` on each path from
`list`:

```scala
import wvlet.uni.io.IO

// The direct children of src, sorted by name, hidden files included
val entries = IO.listInfo("src")
val sources = entries.filter(_.isFile).map(e => e.fileName -> e.size)
```

Each entry has the path, type, size, modification time (in milliseconds), and POSIX permissions.
Symbolic links are not followed. On Windows, a directory junction has the type `Other`, or
`SymbolicLink` on Node.js. For access checks, owner, and group, call `info`.

## Async operations

The async operations return a `Future`. On browser pages, they use the same
[in-memory files](#cross-platform-support) as the sync operations.

```scala reset
import wvlet.uni.io.{IO, IOPath, FileInfo}
import scala.concurrent.Future

// Async read/write
val content: Future[String] = IO.readStringAsync("data.txt")
val bytes: Future[Array[Byte]] = IO.readBytesAsync("image.png")

val written: Future[Unit] = IO.writeStringAsync("output.txt", "hello")

// Async directory listing and metadata
val files: Future[Seq[IOPath]] = IO.listAsync("src")
val info: Future[FileInfo] = IO.infoAsync("file.txt")
```

## Compression

`Gzip` and `Zstd` compress byte arrays and files. See [Compression](./compression).

## Cross-platform support

| Operation | JVM | Native | JS (Node.js) | JS (browser page) | JS (Web Worker) |
|-----------|-----|--------|--------------|-------------------|-----------------|
| Sync read/write | Yes | Yes | Yes | In memory | No |
| Async read/write | Yes | Yes | Yes | In memory | No |
| Directory operations | Yes | Yes | Yes | In memory | No |
| File metadata | Yes | Yes | Yes | In memory | No |
| Temporary files | Yes | Yes | Yes | In memory | No |
| Durable and atomic writes | Yes | Yes | Yes | No | No |
| File handles (`openFile`) | Yes | Yes | Yes | No | No |
| File locks (`tryLock`) | Yes | Yes | No | No | No |

On a browser page, `IO` keeps files in the memory of the page. The files are lost when the page
reloads or closes, and other tabs don't see them. To keep files, use
[`Opfs`](#origin-private-file-system).

In Web Workers, `IO` has no file system. Sync operations throw `UnsupportedOperationException`, and
async operations return a failed `Future`.

## Origin private file system

In browsers, `wvlet.uni.io.Opfs` (Scala.js only) keeps files in the
[origin private file system](https://developer.mozilla.org/en-US/docs/Web/API/File_System_API/Origin_private_file_system).
The files survive page reloads. `Opfs` works on pages and in workers. All operations return `Rx`,
and each run of the `Rx` runs the operation again:

```scala skip
import wvlet.uni.io.Opfs
import wvlet.uni.rx.Rx

val saved: Rx[String] =
  for
    _    <- Opfs.writeString("notes/today.txt", "hello")
    _    <- Opfs.appendString("notes/today.txt", " world")
    text <- Opfs.readString("notes/today.txt")
  yield text

val part = Opfs.readRange("notes/today.txt", offset = 6, length = 5)
val all  = Opfs.list("notes")
val size = Opfs.info("notes/today.txt").map(_.size)
val gone = Opfs.deleteRecursively("notes")
```

- Paths start at the private root, so `a.txt` and `/a.txt` are the same file. Writes create missing
  parent folders. Missing files behave as in `IO`.
- Appends and `WriteMode.CreateNew` from several tabs and workers don't lose data if all writers use
  `Opfs`.
- A failed write keeps the old content. A new file appears once its first write completes, so closing
  the page midway leaves no partial file. The content is kept in a hidden `.<name>.uni-new` file until
  then. `list` leaves files with such names out, so don't use them for your own files.
- Browsers may evict the files when space runs low. Request `navigator.storage.persist()` to keep them.
- `Opfs.isSupported` is false outside secure contexts (HTTPS or localhost), in Node.js, and in browsers
  without `createWritable`, such as older versions of Safari.
- `Opfs.file(path)` returns the file as a browser `File`, and
  [`BlobSource.ofOpfs`](../cloud/parquet#reading-browser-files) reads it as Parquet.

### Synchronous access in workers

In a dedicated worker, `Opfs.openSync(path)` opens a file for synchronous reads and writes. It
creates the file if needed. `Opfs.openSyncForRead(path)` opens an existing file for reading only.
Check `Opfs.isSyncSupported` first.

```scala skip
val updated: Rx[Unit] = Opfs
  .openSync("data/pages.bin")
  .flatMap { file =>
    file.write(0, Array[Byte](1, 2, 3))
    file.append(Array[Byte](4))
    val head = file.read(offset = 0, length = 2)
    file.flush()
    file.closeAsync
  }
```

- Writes change the file in place. If the worker stops midway, the file keeps what was written so far.
- While a file is open, other `Opfs` reads, writes, and deletes of it fail with `IOOperationException`.
  If the file is open for reading only, other reads still work.
- `closeAsync` completes when other code can use the file again.
- Don't change a file in place while a `File` or `BlobSource` made from it is in use.
