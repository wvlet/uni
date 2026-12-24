# Keep files and links when a JVM move or copy meets its own source

## Goals

- `FileSystem.move` never deletes the only copy of a file.
- `FileSystem.copy` of a link onto itself, or onto the link it points to, removes no link.

## Background

- A rename onto a non-empty folder fails, so `move` copies and then deletes the source.
- If a folder of the target leads into the source, the copy lands in the source and is deleted with it. This happens through a link, and also without one: moving `a/b` onto `a` when `a/b/b` exists.
- `Files.copy` deletes a target link before it opens the source, which fails when the source leads through that link.
- PR 1521 fixed the "same file" case on Scala Native only.

## Design

Lane: Express. A fix with a clear diagnosis; the direction and the merge were approved on 2026-12-23.

- A move that falls back to a copy fails with an `IOOperationException` when a folder of the target is inside the source, or when a file would be copied onto itself. Nothing is deleted.
- The folder check goes into the shared `CopyGuard`, so Scala Native gets it too: "same file" alone misses a target link to *another* folder of the source.
- A copy of one entry onto itself does nothing. A copy onto a link to the same file replaces the link with the content, as before.
- The tests of `NativeSelfCopyTest` move to `uni/.jvm-native` and run on both platforms.

## Alternatives and Why Not?

- **Check the whole target before copying.** Costs a second walk, and files copied before a failure already stay in the target.
- **Skip the shared files and delete the rest.** Leaves links to deleted folders.
