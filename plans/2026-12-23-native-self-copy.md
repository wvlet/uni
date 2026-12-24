# Keep a file that is copied onto itself on Scala Native

## Goals

- `FileSystem.copy` never loses the content when the source and the target are one file: the same path, a symbolic link in either direction, a hard link, or a path through a linked folder or Windows junction.

## Background

- Scala Native opens the source, then opens the target with truncation, so the first read finds an empty file. The JVM and libuv compare file identities first.
- `move` uses this copy when a rename fails, then deletes the source. A rename onto a non-empty folder fails, and so does any rename onto an existing file on Windows. So a copy that only skips would let `move` delete the last copy.

## Design

Lane: Express. A bug fix with a clear diagnosis, approved before the start.

- Compare file identities (device and inode, or volume and file index on Windows), not canonical paths, so hard links are covered too.
- When both are one file, leave it alone. When the target itself is a symbolic link to the source, replace the link with a copy, as the JVM does. `move` then stays safe.
- When `move` falls back to a copy and the target path leads to the source through a linked folder, fail before anything is deleted.
- Shared tests cover files and folders; the Windows job covers junctions and hard links there.

## Alternatives and Why Not?

- **Compare `getCanonicalPath`.** Misses hard links.
- **Copy to a temporary file, then rename.** Changes permissions and breaks links for every copy.
