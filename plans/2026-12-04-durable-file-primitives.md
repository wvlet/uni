# Durable, atomic file primitives in uni FileSystem

## Goals

- Let code that stores data on local disk (first user: wvlet L-Store `LocalLogStorage`) write, publish, and replace files crash-safely through `wvlet.uni.io.FileSystem` alone, on JVM, Scala.js/Node, and Scala Native.
- After a uni release, wvlet can collapse `NioLocalLogStorage` (.jvm-native) and `NodeLocalLogStorage` (.js) into one shared implementation, and fsync uni-written Parquet files too.
- Shared callers can catch `java.io.IOException` for every file-system failure on every platform.

## Background

- uni has no fsync anywhere. JVM and Native `writeBytes` close without forcing; Node writes with `writeFileSync`.
- `move(overwrite = false)` checks for the target and then renames on Node and Native, so two writers can both "win". On JVM, `Files.move` without `ATOMIC_MOVE` also falls back to copy + delete on any `FileSystemException`, which is not atomic.
- uni's `NoSuchFileException`, `FileAlreadyExistsException`, and `IOOperationException` extend `Exception`, not `IOException`. On Node only `EEXIST` is mapped (and only in writes); every other fs error leaks as `js.JavaScriptException`. In wvlet this broke L-Store's Committer, which retries only `IOException`.
- JVM recursive `list` uses `Files.walk`, which throws `UncheckedIOException(NoSuchFileException)` when a file vanishes mid-walk; L-Store's compaction deletes files while readers list.
- Scala Native javalib 0.5.13 already provides `FileChannel.force`, `Files.createLink` (link(2) / CreateHardLinkW), and `Files.move(ATOMIC_MOVE)` (rename(2) / MoveFileExW). wvlet's `NioLocalLogStorage` runs on both JVM and Native with these, so JVM and Native can share one java.nio implementation; uni already has a `.jvm-native` source folder.
- Windows Native runs in CI (`test_native_3_windows`), but its path filter matches `**/.native/**` only, so shared `.jvm-native` code needs a manual `gh workflow run test.yml --ref <branch>` dispatch (per `design/platforms.md`) or a filter update.

## Design

Lane: **Standard** — new public API on a data-storage path (an always-gate area).

User flow (a storage engine committing a log entry):
1. Write the payload to a temp file in the target folder with `sync` on: bytes are on disk when the call returns.
2. Publish it under its final name with `moveIfAbsent(tmp, final)`: `true` means published; `false` means another writer owns the name, and the temp file is left for the caller to delete.
3. Or overwrite a pointer file with `atomicReplace(tmp, pointer)`: readers see the old or the new file, never a partial one.
4. Call `syncDirectory(folder)` so the new name itself survives a crash.
5. On any failure, catch `IOException` (with `NoSuchFileException` / `FileAlreadyExistsException` as subtypes) and retry or clean up.

Decisions:
- **Durable write** — a new `WriteOptions(mode, sync)` with `withMode` / `withSync`, accepted by `writeBytes`, `writeString`, and `writeStream` alongside the existing `WriteMode` overloads. With `sync`, the data is fsynced before close (JVM/Native `FileChannel.force`, Node `fsyncSync`). Existing calls keep their behaviour and cost.
- **Put-if-absent** — `moveIfAbsent(source, target): Boolean` for regular files: hard link to `target`, then unlink `source`. Returns `false` on `EEXIST`, never overwrites. Filesystems without hard links throw `IOException` rather than silently falling back to a racy path.
- **Atomic replace** — a new `atomicReplace(source, target)`: one `rename` / `MoveFileExW(REPLACE_EXISTING)`; it throws instead of copying when source and target are on different filesystems. `move` keeps its current best-effort contract (copy fallback, directories) and its Scaladoc says so.
- **Folder fsync** — `syncDirectory(path)`: fsync of the folder on POSIX (JVM, Native, Node); a no-op on Windows (all three runtimes) and in browsers, where folder metadata durability is not controllable.
- **Exceptions** — uni's three exception classes become subclasses of `java.io.IOException` (same names and packages; existing `catch Exception` still works). Node maps every fs error through one helper: `ENOENT` → `NoSuchFileException`, `EEXIST` → `FileAlreadyExistsException`, anything else → `IOOperationException` whose message carries the Node error code. JVM and Native map `java.nio.file` exceptions to the uni ones in the new methods.
- **Concurrent-delete-tolerant listing** — recursive `list` (JVM, Native, Node) skips entries that vanish mid-walk instead of failing; a missing root still returns an empty list as today. Default behaviour, no new option.
- **Browsers** — writes with `sync` off keep working against the in-memory store as today; `sync` on, `moveIfAbsent`, and `atomicReplace` throw `UnsupportedOperationException` naming the operation, because the in-memory store cannot honour a durability promise.
- **Wiring** — `object FileSystem` forwards each new method to the platform impl, and `IO` exports them, so no base default can silently drop `sync`.
- **Scope limits** — new primitives are sync only (no `...Async` variants); the Node error mapping also covers the existing async paths. `IOPath` methods plus `String` overloads with Scaladoc.
- **Docs** — `docs/core/filesystem.md` gains a "Durable writes" section (the flow above) and notes that the exceptions now extend `IOException`.
- **Tests** — shared `FileSystemTest` cases run on JVM, Node, and Native: sync writes round-trip, `moveIfAbsent` returns `false` on a taken name and leaves both files intact, a thread race on JVM and Native where exactly one of N writers wins, `atomicReplace` over an existing file, `syncDirectory` succeeds, Node error mapping, and listing while another thread deletes files.

- **CI** — add `.jvm-native` paths to the Native path filter so Windows Native runs on this and later PRs.

Open questions for the card:
- Atomic replace as a separate `atomicReplace` method (recommended: `move` keeps its directory and cross-filesystem behaviour) or an atomic flag on `move`.
- Optional 7, a public Node fs facade: recommend **not** making one; items 1–6 cover what `NodeLocalLogStorage` uses, so the facade becomes unnecessary.
- Optional 8, a `java.security.SecureRandom` shim on Native for `UUID.randomUUID`: recommend a **separate PR**. Defining a `java.*` class from uni is a link-time override with its own risks, and wvlet can use uni's `UUIDv7` / `SecureRandom` meanwhile.

Follow-up after release (out of scope): wvlet bumps `UNI_VERSION`, merges the two LocalLogStorage implementations into one over uni's FileSystem, and fsyncs uni-written Parquet data files.

## Alternatives and Why Not?

- A `sync: Boolean` parameter on `writeBytes` — a third positional parameter on an overloaded method with defaults; `WriteOptions` follows `ListOptions` / `CopyOptions` and leaves room for more options.
- Make `move(overwrite = false)` itself atomic — it handles directories and cross-filesystem moves today; turning those into errors would break existing callers.
- Linux `renameat2(RENAME_NOREPLACE)` for put-if-absent — Linux only, and not exposed by Native javalib or Node; hard links work on POSIX, macOS, and Windows.
- A new `FileSystemException(code)` type for Node errors — `IOOperationException` with the code in its message is enough for retry logic and adds no new type.
