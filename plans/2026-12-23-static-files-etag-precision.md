# Use the full timestamp precision in the ETag of StaticFiles

## Goals

- A file that is rewritten with the same size within one millisecond gets a new `ETag`, so clients don't keep the old version.

## Background

- The tag has the size and the modification time in milliseconds. File systems keep nanoseconds.

## Design

- Lane: Express. A fix with a clear cause.
- The tag uses the modification time in nanoseconds, as far as the platform reports it, on the JVM, Node.js, and Native.
- On Native, `FileInfo.lastModified` now has this precision too, as on the JVM. On Windows, Native still reports milliseconds.
- Remaining limit: some systems advance file times only every few milliseconds. Two writes of the same size in one such step still get the same tag.

## Alternatives and Why Not?

- Send no tag for a file that changed just now: range requests on a new file would then lose the check that the file is still the same.
- Hash the content: every request would read the whole file, even for a 304.
