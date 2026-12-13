# FileHandle preallocation and fstat-free append

## Goals

- Make `datasync()` cheaper than `sync()` for a log that commits small records, so wvlet-oltp's open-segment path (wvlet/wvlet#3169) beats the old reopen-plus-fsync path instead of tying with it.
- Remove the fstat that every `append` makes.

## Background

- #1327 added `FileSystem.openFile` handles. `append` writes at `channel.size()` / `fstat().size` on each call.
- When a write grows the file, fdatasync must also commit the new size, so it costs as much as fsync.
- Measured on spark2 (more in the PR description) (Linux 6.17, ext4, NVMe), 256-byte pwrite plus one sync per commit, 3000 commits:
  - grow + fsync: 3.9–4.1 ms; grow + fdatasync: 3.7–4.0 ms;
  - `fallocate(KEEP_SIZE)` + fdatasync: 4.0–4.1 ms (no gain: the size still grows);
  - `posix_fallocate` + fdatasync: 1.5 ms;
  - zero-filled file + fdatasync: 1.3 ms.
- So the file size must already cover the region before the writes; reserving blocks beyond the size does not help.
- Closed handles: `FileHandleBase.checkOpen` already throws `IOOperationException` on every call after `close`. No NPE bug to fix; the new method gets the same check and a test.

## Design

Lane: Standard (new public API), with the direction given in the launch prompt. Merge waits for the user's approval.

- User flow (wvlet-oltp segment writer):
  - open a segment, `preallocate(segmentSize)`;
  - write each record at its own tracked offset with `write(position, …)`, then `datasync()`;
  - on reopen, scan records by framing and CRC to find the valid end, and continue writing there.
- New `FileHandle.preallocate(size: Long)`: grows the file to at least `size` bytes with blocks reserved; never shrinks it and never changes existing bytes.
  - After it, the file size no longer marks the logical end. Callers track their own offset and find the end by their own framing or CRC. The docs say this.
- Every platform writes zeros over the new region in 1 MiB chunks (Node.js reuses one zeroed buffer). Browsers keep the existing `UnsupportedOperationException` at `openFile`.
  - First built `posix_fallocate` (Linux Native) and `F_PREALLOCATE` + `ftruncate` (macOS Native) through a C shim. The spark2 benchmark then showed `posix_fallocate` gives no gain at 4 KiB records (4.0 ms, same as growing), because each first write to an unwritten extent makes fdatasync journal the conversion. Zero-fill stayed at 1.3 ms at both record sizes, so the shim was dropped.
- `append` keeps the end of the file in the handle: one fstat on the first append, then none. `write`, `truncate`, and `preallocate` update it; a failed write drops it so the next append reads the size again.
  - Rule, documented: one writing handle per file, and no outside writers while it is open. `size` still asks the OS.
  - After `preallocate`, `append` writes after the reserved region; preallocating callers use `write(position, …)`.
- Docs: `datasync` is cheaper than `sync` only when writes stay inside the current size; `docs/core/filesystem.md` and the scaladoc get that, the one-writer rule, and a preallocate example.
- Tests on JVM, Native, and Node.js cover preallocate then write at offsets then reopen and read, size after preallocate, append position across appends, writes, and truncate, and closed-handle errors.
- A micro-benchmark (append + datasync with and without preallocation) runs on spark2 and goes in the PR description, not CI.

## Alternatives and Why Not?

- `preallocate(offset, length)`: no caller needs a hole in the middle; a target size is simpler.
- `fallocate(FALLOC_FL_KEEP_SIZE)`: measured no gain, since each write still grows the size.
- `posix_fallocate` / `F_PREALLOCATE`: no datasync gain once records reach a block (see Design); could return as an option for callers that only want to reserve space early.
- JVM `posix_fallocate` through FFM: needs Java 22+ and a Linux/macOS split for a small gain over zero-fill.
- Making `append` write into the preallocated region (a settable append position): mixes two offset models; the launch prompt asks callers to write at their own offset.
