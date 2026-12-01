# Parquet in the `uni` module

## Context

`2026-11-20-pure-scala-parquet-reader.md` put the reader in its own module, `uni-parquet`, because its roughly 6k lines were "too much to add to every `uni` user". It grew to about 23k lines with the writer, datasets, and Delta Lake and Iceberg tables, but it has no dependency besides `uni`. Elsewhere in this repo, modules split only to isolate a dependency (`uni-netty` for Netty); `uni` already holds the LLM APIs, object storage, MCP, telemetry, Markdown, and YAML. The Parquet codecs (Snappy, LZ4, Inflate, ZSTD, Brotli) were `private[parquet]` in that module, out of reach of the HTTP client and the rest of `uni`. Plan: `plans/2026-11-22-parquet-into-uni.md`.

## Decision

- `wvlet.uni.parquet` moves into `uni` with its package unchanged, and the `uni-parquet` artifact is removed. Users drop the `uni-parquet` dependency; `uni` is enough.
- Size: the Scala.js and Scala Native linkers drop code an app never reaches, so an app that doesn't read Parquet pays nothing there. On the JVM the `uni` jar grows by about 2.2 MB (7.5 MB before); classes load lazily.
- The Native test binary stays on Immix, `uni`'s default; the Boehm deadlock note from the old module moves to `uni`'s `nativeSettings`.
- Test fixtures move to `uni/src/test/resources/{parquet,codec}` and the generator scripts to `uni/scripts/`. Files the writer creates now say `created_by = "uni"`.
- `uni-npm` and the Parquet benchmark depend on `uni`.

## Consequences

- One artifact for everything Uni does without outside dependencies, which matches how `uni` is documented.
- `uni`'s clean compile and its Native test link get slower; sbt 2's cache keeps incremental builds close to before.
- Next: the codecs move to `wvlet.uni.io.codec` (still internal) so other `uni` code can use them.
- Supersedes the "separate cross-built module" item of `2026-11-20-pure-scala-parquet-reader.md`.

## Addendum: codecs in `wvlet.uni.io.codec`

- Snappy, LZ4 (block), Inflate, ZSTD, and Brotli, their compressors, `WideCopy`/`Word8`, and `ByteBuf` move from `wvlet.uni.parquet.codec` to `wvlet.uni.io.codec`, next to `wvlet.uni.io.Gzip`. They stay internal (`private[uni]`); a public API (for example HTTP `Content-Encoding: zstd`/`br`) is a separate decision.
- They throw `CodecException` (internal) instead of `ParquetException`. Parquet's call sites (`Codecs.decompress`, `Compressors.compress`, and Avro blocks) wrap it back into a `ParquetException` with the same message, so Parquet users still catch `ParquetException`; the messages now say "Corrupt compressed data" or "Unsupported compression feature".
- The Parquet-specific parts stay in `wvlet.uni.parquet.codec`: the `CompressionCodec` dispatch (`Codecs`, `Compressors`) and Hadoop's LZ4 framing (`Lz4Hadoop`).

## Addendum: `wvlet.uni.cloud.parquet`

The package is now `wvlet.uni.cloud.parquet`, and Iceberg and Delta are the sibling packages `cloud.iceberg` and `cloud.delta`; see the "data formats under `wvlet.uni.cloud`" addendum of `2026-11-21-package-layout.md`.

## Addendum: public `wvlet.uni.io.Zstd`

- ZSTD has a public API beside `Gzip`; `wvlet.uni.io.codec` stays internal. It throws `ZstdException` (an `IOException`, like corrupt gzip data), since `CodecException` is internal and wrapped at each boundary.
- Decompression is bounded by default (`maxSize`, 256 MiB) and grows its buffer block by block, so neither a claimed content size nor a retry loop decides how much memory a small input takes. The buffer doubles across frames rather than stopping at each frame's end, which copied all earlier output for every small frame (98 s for 100,000 frames, now 44 ms). Block sizes are checked against the window when growing, so the spare room in the buffer never decides whether a frame is valid.
- Only the public API verifies checksums: Parquet and Avro reads keep their cost, as their callers know the decoded size or bound it.
- It holds whole inputs in memory. HTTP `Content-Encoding: zstd` is a separate decision, since streaming needs an incremental codec.
