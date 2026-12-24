# Copies replace a symbolic link at the target on every platform

## Goals

- `FileSystem.copy` with `overwrite` onto a symbolic link replaces the link and leaves the file it points to unchanged, on the JVM, Scala Native, and Node.js. This also holds for a link to nothing and inside a folder copy.
- A `move` that falls back to a copy then loses no file when the target holds a link into the source.

## Background

- The JVM replaces the link. Scala Native and Node.js 24 write through it: they change the file it points to, and create that file when it is missing.
- On Scala Native, a move of `a.txt` onto a link to `source/b.txt` writes A into `b.txt`, then deletes the source. The content of `a.txt` is gone.
- `Files.copy` on the JVM deletes the link before it opens the source. When the source path leads through that link, the copy fails and the link is gone (checked on JDK 25).
- Without `overwrite`, Scala Native doesn't see a link to nothing: `copy` writes through it. A `move` on Scala Native or Node.js replaces it.
- A Node.js `move` is a plain rename with no copy fallback, so it has no such data loss.

## Design

Lane: Express. The direction and the merge were approved before the start (2026-12-23).

- One rule for all platforms, the JVM's: a copy replaces a link at the target, as `rename` and `cp --remove-destination` do.
- First open the source, then remove the link. A source that can't be read leaves the target as it was.
- Resolve the source before the link goes, since the source path may lead through it.
- A link copied onto itself stays a link.
- Without `overwrite`, a link at the target counts as existing, also when it leads to nothing.
- A linked folder in the target of a folder copy is still entered, not replaced, as today on every platform.
- Plain writes (`writeString`, `writeStream`, `openFile`) keep following links.
- Shared tests cover the three platforms; the Windows job covers file links made with `mklink`.

## Alternatives and Why Not?

- **Write through links everywhere.** Changes the JVM, and keeps the data loss in moves.
- **Copy to a temporary file, then rename it over the link.** Atomic, but it can leave temporary files behind and needs write access for a second name.
