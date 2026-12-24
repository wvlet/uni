# One rule for links in recursive listings and copies

## Goals

- `FileSystem.list(recursive)` returns the same entries on the JVM, Node.js, and Scala Native.
- A recursive copy never loses files silently.

## Background

- The JVM doesn't enter links, but enters Windows junctions. Node.js and Native enter both, and repeat a link cycle until the system's limit on links stops them.
- The JVM copy makes an empty folder from a link to a folder. Its files are missing, with no error. Node.js and Native copy them.
- Parquet datasets on local disks find their files with a recursive listing.

## Design

- Lane: pre-approved by the user on 2026-12-23, so work proceeds.
- **Listings:** a link or junction is listed and not entered. A listed path that is itself a link is still listed (PR 1472).
- **Copies:** follow links on every platform, so the copy holds the files. A link back to a folder that contains it is an error, and so is entering the target or a folder in it. Both could otherwise run without end.
- **Datasets:** read the same files as today on each platform. Changing that waits for the user.

## Alternatives and Why Not?

- Copy links as links: relative links would break, and Windows needs a permission to create them. Node.js and Native would stop copying files they copy today.
- Skip a link cycle: that leaves files out silently.
