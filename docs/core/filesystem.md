# FileSystem

Cross-platform file I/O abstraction for JVM, Scala.js (Node.js and browser), and Scala Native.

Uni's `IO` object is the single entry point for file operations — it exposes path
construction, reads, writes, directory listings, metadata, and async variants
uniformly across platforms.

```scala
import wvlet.uni.io.IO

// Read and write files — pass paths as plain strings
val content = IO.readString("config.json")
IO.writeString("output.txt", "hello")

// Use IO.path(...) to build an IOPath for composition or to inspect parts
val path = IO.path("/home/user") / "documents" / "file.txt"
println(path.fileName)   // "file.txt"
println(path.extension)  // "txt"
```

## Paths

For most `IO` operations — read/write, list, copy, move, delete, exists,
watch, and the gzip/zip helpers — you can pass paths as plain `String`s
and skip the `IO.path(...)` wrapper. `IOPath` is Uni's cross-platform path
abstraction — reach for it (via `IO.path(...)`) when you need composition
(`/`), path queries (`fileName`, `parent`, `extension`, ...), or path
arithmetic (`normalize`, `relativeTo`). A few APIs that take an
`Option[IOPath]` (such as the `directory` parameter of
[`createTempFile`](#temporary-files)) still expect an `IOPath`.

### Creating Paths

```scala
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

### Path Properties

```scala
val path = IO.path("/home/user/project/README.md")

path.fileName    // "README.md"
path.baseName    // "README"
path.extension   // "md"
path.isAbsolute  // true
path.segments    // Seq("home", "user", "project", "README.md")
path.parent      // Some(IO.path("/home/user/project"))
```

### Path Operations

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

// Checks
path.startsWith(IO.path("/home"))  // true
path.endsWith(IO.path("README.md"))  // true
```

## Reading and Writing Files

### Reading Files

```scala
import wvlet.uni.io.IO

// Read as string (UTF-8)
val text: String = IO.readString("data.txt")

// Read as bytes
val bytes: Array[Byte] = IO.readBytes("data.txt")

// Read line by line
val lines: Seq[String] = IO.readLines("data.txt")
```

### Writing Files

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

### WriteMode

| Mode | Description |
|------|-------------|
| `CreateNew` | Create a new file, fail if it already exists |
| `Create` | Create or truncate the file (default) |
| `Append` | Append to the file, create if it doesn't exist |

### Durable and Atomic Writes

A storage engine that must survive crashes and concurrent writers combines four operations:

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

- `WriteOptions.withSync(true)` flushes the data to the storage device before `writeBytes` or
  `writeString` returns, or before the stream from `writeStream(path, options)` closes.
- `moveIfAbsent(source, target)` is a put-if-absent: of several concurrent callers, exactly one
  gets `true`. It uses a hard link, so both paths must be on the same file system.
- `atomicReplace(source, target)` renames over an existing file in one step, so readers see the old
  or the new file and never a partial one. Use it for pointer or manifest files.
- `syncDirectory(dir)` makes created, renamed, or deleted names in `dir` durable. It does nothing on
  Windows, where directory handles cannot be synced.

`move` stays a best-effort operation: it falls back to copy and delete across file systems. Use
`moveIfAbsent` or `atomicReplace` when other processes may touch the target.

On Node.js, these operations cover the low-level `fs` calls a storage engine would otherwise import
itself, so Scala.js code can share one implementation with the JVM and Native:

| Node.js `fs` | uni FileSystem |
|--------------|----------------|
| `openSync(path, 'wx')` | `WriteMode.CreateNew` |
| `writeSync` + `fsyncSync` | `WriteOptions.withSync(true)` |
| `linkSync` + `EEXIST` check | `moveIfAbsent` |
| `renameSync` | `atomicReplace` |
| `openSync(dir, 'r')` + `fsyncSync` | `syncDirectory` |

### File Handles

An append-only log keeps its file open and forces each group commit to disk. `IO.openFile` returns a
`FileHandle` for that:

```scala
import wvlet.uni.control.Control
import wvlet.uni.io.{IO, OpenMode, OpenOptions}

Control.withResource(IO.openFile("data/log/segment-0001.log")) { log =>
  val pos = log.append(record)      // returns the position the record starts at
  log.datasync()                    // fdatasync: the record and the file size are durable

  val header = log.read(0L, 16)      // positional read (pread)
  log.truncate(validLength)          // drop a torn record at the end
}
```

- `OpenOptions.default` opens for reading and writing and creates the file if it is missing.
  `withMode(OpenMode.CreateNew)` fails if the file exists, `OpenMode.Truncate` empties it, and
  `OpenOptions.readOnly` opens an existing file for reading only.
- `append` writes at the end of the file, and `write(position, data)` writes at a given position.
  Both take a whole array or a slice.
- `read(position, buffer, offset, length)` reads without a shared file position, and `readFully`
  throws `EOFException` when the file ends early.
- `datasync()` forces the data and the size (fdatasync). `sync()` also forces the other metadata
  (fsync). On Windows, both call `FlushFileBuffers`.
- A handle is not thread-safe, and `append` expects the handle to be the file's only writer.

| Node.js `fs` | uni `FileHandle` |
|--------------|------------------|
| `openSync(path, flags)` | `IO.openFile(path, options)` |
| `writeSync(fd, buf, off, len, pos)` | `write(position, data, offset, length)` |
| `readSync(fd, buf, off, len, pos)` | `read(position, buffer, offset, length)` |
| `ftruncateSync` | `truncate` |
| `fsyncSync` / `fdatasyncSync` | `sync()` / `datasync()` |

### Checksums

`CRC32` computes the gzip and zip checksum. It uses the CPU's CRC instructions on the JVM, zlib on
Scala Native, and Node's `zlib.crc32` where it exists. For data that arrives in pieces, update a
`CRC32()` as each piece is written; the value matches `CRC32.compute` on the whole:

```scala
import wvlet.uni.io.CRC32

val crc = CRC32()
crc.update(header)
crc.update(block, 0, blockLength)
val checksum: Int = crc.value
```

### Errors

Every operation, sync or async, reports the same failure with the same exception on the JVM, Scala
Native, Node.js, and in browsers. The exceptions are in `wvlet.uni.io` and extend `java.io.IOException`,
so shared code can catch them without `java.nio.file` types, which Scala.js doesn't have.

| Failure | Exception |
|---------|-----------|
| The path doesn't exist | `NoSuchFileException` |
| The target exists (`WriteMode.CreateNew`, `copy`/`move` without overwrite, `createDirectory` over a file) | `FileAlreadyExistsException` |
| Anything else | `IOOperationException`, with a `FileErrorCode` in `code` |

`FileErrorCode` names the common causes: `NotDirectory` (a file sits where a folder is expected),
`IsDirectory` (reading or writing a folder as a file), `NotEmpty` (deleting a folder with entries),
`PermissionDenied`, and `Other`. Branch on the code rather than the message, which differs by platform:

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

A missing path is not an error for the checks and cleanup calls: `exists` returns false, `info` returns
`FileInfo.notFound`, `list` returns an empty list, and `delete` returns false. A recursive `list` skips
files and folders that are deleted while it walks.

## Directory Operations

### Listing Files

```scala
import wvlet.uni.io.{IO, ListOptions}

// List immediate children
val files = IO.list("src")

// Recursive listing
val allFiles = IO.list("src", ListOptions().withRecursive(true))

// Filter by extension
val scalaFiles = IO.list("src",
  ListOptions()
    .withRecursive(true)
    .withExtensions("scala")
)

// Filter by glob pattern
val testFiles = IO.list("src",
  ListOptions()
    .withRecursive(true)
    .withGlob("**/*Test.scala")
)

// Limit depth
val shallow = IO.list("src",
  ListOptions()
    .withRecursive(true)
    .withMaxDepth(2)
)

// Include hidden files
val withHidden = IO.list("src", ListOptions().withIncludeHidden(true))
```

### Creating, Deleting, Copying, Moving

```scala
import wvlet.uni.io.{IO, CopyOptions}

// Create directory (including parents)
IO.createDirectory("a/b/c")

// Create only if it doesn't exist
IO.createDirectoryIfNotExists("output")

// Delete file or empty directory
IO.delete("temp.txt")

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
IO.move("old.txt", "new.txt")
IO.move("old.txt", "new.txt", overwrite = true)
```

### Temporary Files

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

## File Metadata

```scala
import wvlet.uni.io.{IO, FileType}

val info = IO.info("README.md")

info.fileType      // FileType.File
info.size          // file size in bytes
info.lastModified  // Option[Instant]
info.createdAt     // Option[Instant]
info.isFile        // true
info.isDirectory   // false
info.isReadable    // true
info.isWritable    // true
info.isExecutable  // false
info.isHidden      // false

// Existence checks
IO.exists("README.md")       // true
IO.isFile("README.md")       // true
IO.isDirectory("src")        // true
```

### FileType

| Type | Description |
|------|-------------|
| `File` | Regular file |
| `Directory` | Directory |
| `SymbolicLink` | Symbolic link |
| `Other` | Other file type |
| `NotFound` | Path does not exist |

## Async Operations

All async operations return `Future[...]`. On browser pages they use the same [in-memory files](#cross-platform-support) as the sync operations.

```scala
import wvlet.uni.io.{IO, IOPath, FileInfo}
import scala.concurrent.Future

// Async read/write
val content: Future[String] = IO.readStringAsync("data.txt")
val bytes: Future[Array[Byte]] = IO.readBytesAsync("image.png")

val written: Future[Unit] = IO.writeStringAsync("output.txt", "hello")

// Async directory listing
val files: Future[Seq[IOPath]] = IO.listAsync("src")

// Async metadata
val info: Future[FileInfo] = IO.infoAsync("file.txt")
val exists: Future[Boolean] = IO.existsAsync("file.txt")
```

`IOPath` and `FileInfo` are the underlying types — import them when you need
explicit type annotations.

## Compression

`Gzip` and `Zstd` compress byte arrays and files. See [Compression](./compression).

## Cross-Platform Support

| Operation | JVM | Native | JS (Node.js) | JS (browser page) | JS (Web Worker) |
|-----------|-----|--------|--------------|-------------------|-----------------|
| Sync read/write | Yes | Yes | Yes | In memory | No |
| Async read/write | Yes | Yes | Yes | In memory | No |
| Directory operations | Yes | Yes | Yes | In memory | No |
| File metadata | Yes | Yes | Yes | In memory | No |
| Temporary files | Yes | Yes | Yes | In memory | No |
| Durable and atomic writes | Yes | Yes | Yes | No | No |
| File handles (`openFile`) | Yes | Yes | Yes | No | No |

On a browser page, `IO` keeps files in the page's memory, for both sync and async operations. They are
lost when the page reloads or closes, and other tabs don't see them. To keep files, use
[`Opfs`](#origin-private-file-system), which also works in workers.

In Web Workers, `IO` has no file system: sync operations throw `UnsupportedOperationException`, async
operations return a failed `Future`, and `exists` and `info` report that no file is there.

## Origin Private File System

In browsers, `wvlet.uni.io.Opfs` (Scala.js only) keeps files in the
[origin private file system](https://developer.mozilla.org/en-US/docs/Web/API/File_System_API/Origin_private_file_system),
where they survive page reloads. It works on pages and in workers. All operations return `Rx`, and
run each time the `Rx` runs:

```scala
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

- Paths start at the private root: `a.txt` and `/a.txt` are the same file. Writes create missing
  parent folders. Missing files behave as in `IO`: reads fail with `NoSuchFileException`, `info`
  reports `NotFound`, `list` is empty, and deletes return `false`.
- `Opfs` takes Web Locks, so appends and `WriteMode.CreateNew` from several tabs and workers don't lose
  data, and reading a file waits for a write of it in progress. Code that writes the same files in other ways isn't covered.
- A failed write keeps the old content, or leaves no file if there was none. Closing the page during
  the first write of a file can leave an empty file, so check the content, or write it again, before
  relying on it. So can a failed first write, if the browser refuses to remove the file for about a
  second; the write's error then has the removal's error as suppressed.
- Browsers may evict the files when space runs low. Request `navigator.storage.persist()` to keep them.
- `Opfs.isSupported` is false outside secure contexts (HTTPS or localhost) and in Node.js, where operations
  fail with `UnsupportedOperationException`. It is also false in browsers without `createWritable`, such as
  older versions of Safari, where only the async writes fail.
- `Opfs.file(path)` returns the file as a browser `File`, and
  [`BlobSource.ofOpfs`](../cloud/parquet#reading-browser-files) reads it as Parquet.

### Synchronous Access in Workers

In a dedicated worker, `Opfs.openSync(path)` opens a file for synchronous reads and writes, creating it
if needed. `Opfs.openSyncForRead(path)` opens an existing file for reading only. Check
`Opfs.isSyncSupported` first.

```scala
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
- While a file is open, other `Opfs` reads and writes of it, and deletes of it or its folder, fail at once
  with `IOOperationException`. Reads go on while it is open only for reading, and `info`, `exists`, and
  `list` always work.
- `closeAsync` completes when others can use the file again. After a plain `close()`, that takes until the
  worker yields. A worker that ends releases its files.
- Chromium lets several workers open a file with `openSyncForRead`. Other browsers allow one.
- Don't change a file in place while a `File` or `BlobSource` made from it is in use: reads may mix old and
  new bytes.

## Best Practices

1. **Use `IO` as the single entry point** — `IO.readString(...)`, `IO.list(...)`, etc. Pass paths as plain strings, and use `IO.path(...)` only when you need an `IOPath` value.
2. **Use `Opfs` for browser files that must survive a reload**, since `IO` keeps browser files in memory
3. **Use `ListOptions`** with glob or extension filters instead of filtering results manually
4. **Use `WriteMode.CreateNew`** when you want to avoid overwriting existing files
5. **Use `deleteIfExists`** to avoid error handling for missing files
