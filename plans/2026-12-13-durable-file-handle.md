# Durable file handle and incremental CRC32 in wvlet.uni.io

## Goals

- Let wvlet-oltp's segment log keep one file open across group commits and call `datasync()` (fdatasync), instead of reopening the file, appending, running a full fsync, and closing it on every commit on each of 3 log nodes.
- Let it repair a torn tail with `truncate(n)` instead of rewriting the valid prefix and calling `atomicReplace`.
- Let sorted runs compute their CRC32 while streaming, so a run is no longer built in one buffer and capped at 2 GB.
- Support the JVM, Scala Native (POSIX and Windows), and Node.js through one shared API. Browsers fail with the existing `UnsupportedOperationException`.

## Background

- wvlet-oltp moved to `wvlet.uni.io.FileSystem` so it builds on Scala Native (wvlet/wvlet#3111, #3119 "Known limitations / follow-ups (uni)").
- `FileSystem` has only whole-file and stream operations. `WriteOptions.sync` forces data to disk once, at close.
- On the JVM and Scala Native, `NioDurableFiles` (`.jvm-native`) already implements durable writes with `FileChannel`. Scala Native 0.5.13's `FileChannelImpl` maps `force(false)` to `fdatasync`, `force(true)` to `fsync`, positional reads and writes to `pread`/`pwrite`, and `truncate` to `ftruncate`, and calls `FlushFileBuffers` on Windows.
- `CRC32.compute` is one-shot. `CRC32Compat` uses `java.util.zip.CRC32` on the JVM and Native, and Node's `zlib.crc32` or `TableCRC32` on JS. Both of those also accept a starting CRC.

## Design

- Lane: Standard (new public API in uni-core). The launch prompt fixes the direction, so work proceeds now, and merging waits for the user's approval.
- User flow: open a handle with `FileSystem.openFile(path, OpenOptions.default)`, call `append`, `read`, and `datasync` while the log is live, call `truncate` during recovery, and close the handle with `Resource`/`close()`.
- `FileHandle` (AutoCloseable) offers:
  - `append` (returns the offset it wrote at) and `write(position, ...)`, for `Array[Byte]` and slices;
  - positional `read` (pread) and `readFully`;
  - `size`, `truncate(n)`, `sync()` (fsync), and `datasync()` (fdatasync where the OS has it, otherwise fsync);
  - `close`.
- `OpenOptions` follows the `WriteOptions` style, with `withXXX` setters. It selects read-only or read-write, create if missing (the default), create-new (fail if the file exists), and truncate on open. Missing parent directories are created, as `writeBytes` creates them.
- The handle is never opened with O_APPEND. `append` writes at the current file size (one fstat, cheap next to fdatasync), so positional writes behave the same on every OS. A handle assumes a single writer, which matches a segment log.
- JVM and Scala Native share one `FileChannel` implementation in `.jvm-native`. It needs no POSIX bindings of its own and gets Windows support from the javalib.
- Node.js uses `fs` sync calls on a file descriptor: `openSync`, `readSync`/`writeSync` with a position, `ftruncateSync`, `fstatSync`, `fsyncSync`, and `fdatasyncSync`.
- Errors map to the existing `NoSuchFileException`, `FileAlreadyExistsException`, and `IOOperationException(FileErrorCode)`. A call on a closed handle throws `IOOperationException`.
- Incremental CRC32: `CRC32()` becomes a class with `update(bytes, off, len)`, `value`, and `reset()`. The `CRC32.compute` helpers stay on the companion. It reuses `CRC32Compat` with a starting-CRC parameter (java.util.zip.CRC32 on the JVM and Native, Node's `zlib.crc32(data, value)` or a seeded `TableCRC32` on JS).
- Tests in `uni/src/test` run on the JVM, Native, and Node.js. They cover truncate then reopen, append after reopen, pread at offsets, sync and datasync not throwing, option errors, and incremental CRC matching the one-shot CRC across split points.

## Alternatives and Why Not?

- Raw POSIX `open`/`pwrite`/`fdatasync` bindings on Native: they duplicate what the javalib already does and lose Windows support.
- O_APPEND for `append`: on Linux it makes `pwrite` ignore the position, so the two write paths would conflict.
- A CRC-checking output stream: wvlet can update a `CRC32` while it writes. It can be added later if a caller needs it.
