# Write file streams piece by piece on Node.js

## Goals

- A Parquet or CSV writer on Node.js can write a file larger than its memory.

## Background

- On Scala.js, `FileSystem.writeStream` kept all data in memory until `close()`, also on Node.js, which can write to an open file.

## Design

- Lane: Standard, pre-approved.
- On Node.js, the stream opens the file at once and writes through a 64 KB buffer. `flush()` writes the rest of the buffer.
- As on the JVM and Native, the file now exists from the start, a `CreateNew` conflict fails when the stream is opened, and a writer that stops early leaves a partial file.
- Browsers keep the old behaviour. They have no open file to write to.

## Alternatives and Why Not?

- Node's own `fs.createWriteStream`: it is asynchronous, and `OutputStream` is not.
