# Report FileSystem errors the same way on JVM, Native, and Node

## Goals

- Shared code can catch one set of exception types for every `wvlet.uni.io.FileSystem` failure on JVM, Scala Native, and Scala.js/Node: `NoSuchFileException`, `FileAlreadyExistsException`, `IOOperationException` (all `java.io.IOException`).
- Callers can branch on common causes (permission denied, not a directory, is a directory, directory not empty) without parsing messages.
- Unblocks dropping workarounds like wvlet L-Store's `catch case _: IOException if !fs.exists(path) => None`.

## Background

- #1286 added the three uni exceptions. Node maps every fs error to them (`NodeErrors`); JVM and Native map only in the durable ops (`NioDurableFiles.mapNioErrors`).
- Elsewhere JVM leaks `java.nio.file.*` exceptions (e.g. `readBytes` on a missing file throws `java.nio.file.NoSuchFileException`), and Native leaks `java.io.FileNotFoundException`. Shared code can't name `java.nio.file` types because Scala.js lacks them.
- Native's `FileNotFoundException` covers missing file, permission denied, and opening a directory alike, with only a strerror text in the message.
- Behavior also differs, not only types:
  - `delete` on a non-empty directory throws on JVM but returns false on Native and Node.
  - `createDirectory` where a file already sits: JVM and Node throw, Native silently does nothing.
- The in-memory browser backend (`BrowserFileSystem`) already throws uni types, but with its own choices: `createDirectory` over a file throws `IOOperationException`, not `FileAlreadyExistsException`.
- `StorageException` uses open-ended string codes because cloud vendors send their own; file errors are a closed, small set, so an enum fits better here.
- Some results are already the same everywhere and stay as they are: `info` on a missing path returns `FileInfo.notFound`, `list` on a missing path returns `Seq.empty`, `delete`/`deleteRecursively` on a missing path return false.

## Design

Lane: Standard — changes the public exception surface and the `delete`/`createDirectory` behavior on some platforms.

- **One mapping per platform, applied to every operation.** JVM and Native wrap all reads, streams (`readStream`, `readChunks`, `writeStream`), writes, `createDirectory`, `delete`, `deleteRecursively`, `copy`, `move`, temp files, symlinks, and permissions in one shared jvm-native mapper. Returned streams are wrapped too, so a failure in a later `read`/`write` is also a uni exception. Async variants inherit it (JVM/Native wrap sync calls; Node already maps promise failures).
- **Map by file state where the platform is vague.** A plain `IOException` / `FileNotFoundException` (Native, JVM's "Is a directory", Windows' `AccessDeniedException` for a directory) is classified by checking the path after the failure, in this order: missing → `NoSuchFileException`; a directory where a file was expected → is-directory; a non-directory parent → not-directory; then the nio type or errno (`DirectoryNotEmptyException`/ENOTEMPTY, `AccessDeniedException`/EACCES/EPERM); else other. The original exception is kept as the cause.
- **Add a small code to `IOOperationException` only:** `enum FileErrorCode { NotDirectory, IsDirectory, NotEmpty, PermissionDenied, Other }`, default `Other`.
  - Not-found and already-exists keep their own exception types, so the code doesn't repeat them; callers write `case _: NoSuchFileException` or `case e: IOOperationException if e.code == FileErrorCode.NotEmpty`.
  - Node maps errno directly (ENOTDIR, EISDIR, ENOTEMPTY, EACCES/EPERM); the message keeps the errno text as today.
  - Five values cover what callers act on; anything else is `Other` with the platform message. Adding a value later is source-compatible for callers that keep a default case.
- **Align behavior gaps on the stricter side (JVM's today):**
  - `delete` and `deleteRecursively` return false only for a missing path; any other failure throws (non-empty directory → `NotEmpty`, permission → `PermissionDenied`). Node and Native return false today.
  - `createDirectory` over an existing file throws `FileAlreadyExistsException`; Native's ignored `mkdirs()` failures (including the parent creation in writes) now throw.
  - Missing paths keep returning `Seq.empty` from `list` and `FileInfo.notFound` from `info`.
- **Browser:** the in-memory `BrowserFileSystem` gets the same types and codes. OPFS keeps its behavior; its existing `IOOperationException` throws get a code where the cause is clear.
- **Docs:** each `FileSystemBase` method's Scaladoc names the exceptions it throws; the "Errors" section of `docs/core/filesystem.md` describes all platforms and the code. `for-ai-agents.md` and the `uni` plugin skill stay unchanged: nothing is renamed or removed, and neither page covers FileSystem errors.
- **Tests:** a shared `FileSystemErrorTest` in `uni/src/test` (runs on JVM, Node, Native) asserts the type and code for: reads/streams/chunks/async read of a missing file, reading a directory, `CreateNew` onto an existing file (sync, async, stream), writing under a file used as a parent, `delete` of a non-empty directory, `createDirectory` over a file, `copy`/`move` with a missing source or an existing target. Permission-denied cases are skipped on Windows and when running as root. The Windows Native CI job is dispatched before merge.
- Follow-up (separate PR in wvlet after a uni release): L-Store `LocalLogStorage.read` catches `NoSuchFileException` directly.

## Alternatives and Why Not?

- **Only map to the three existing types, no code.** Fixes the missing-file case, but callers still parse messages for EACCES/ENOTEMPTY; Node's errno would be thrown away.
- **A code on all three exceptions** (shared base class with `def code`, codes `NotFound`/`AlreadyExists` too). One `match` covers everything, but adds a base type and a second way to say "not found".
- **One exception class per cause** (`DirectoryNotEmptyException`, `AccessDeniedException`, …, like java.nio). Same information, but four more public classes that clash by name with java.nio imports on JVM.
- **Expose the raw errno string.** Not portable: JVM and Native don't have it, and Windows codes differ.
- **Rewrite Native reads/writes on `java.nio.file.Files`.** Would get nio types for free on JVM-like paths, but Scala Native's javalib still reports many failures as plain `IOException` (see the Windows hard-link case), so the state check is needed anyway.
