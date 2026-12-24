# Keep a file that Gzip or Zip would write onto itself

## Goals

- `Gzip.compressFile`, `Gzip.decompressFile`, and `Zip.create` never destroy a source file.

## Background

- The JVM and Scala Native open the target, which empties it, before they read the source. If both are one file, its content is gone.
- Node.js reads the source first, so it replaces the file with the result.
- `Zip.create` skips the target by path, so that a folder can hold its own archive. A link to the target is not skipped, and a source that is the target itself is replaced with an empty archive.

## Design

Lane: Express. A fix with a clear diagnosis; the direction and the merge were approved on 2026-12-23.

- Gzip fails with an `IOOperationException` before it opens the target when both paths lead to one file: the same path, a link, or a hard link. All platforms behave the same.
- Zip fails in the same way when a named source is the target.
- Zip still skips the target inside a source folder, now also when a link leads to it.
- One internal `FileSystem.isSameFile` compares file identities on each platform.

## Alternatives and Why Not?

- **Write to a temporary file and rename it.** A compressed file under the same name is rarely intended.
- **Skip a named Zip source that is the target.** Its content would be lost without an error.
