# Public Zstd API

## Goals

- Let users compress and decompress ZSTD data and `.zst` files on every platform, without a native library.

## Background

- Uni has a pure-Scala ZSTD codec, used by Parquet, Arrow, and Iceberg, but it is internal.
- Its callers know or bound the output size, and it ignores frame checksums. A public API reads data it can't trust, and files from the `zstd` command carry checksums.

## Design

- Lane: Standard, as it adds a public API. The user chose this scope.
- User flow: call `wvlet.uni.io.Zstd.compress` or `decompress` (or the file variants) as with `Gzip`. Bad data fails with `ZstdException`, an `IOException`; oversized data with `ZstdSizeLimitException`, and no target file is written. Raise `maxSize` to recover.
- The decoder grows its output block by block up to `maxSize` (256 MiB by default).
- The public API verifies XXH64 checksums. Parquet and Avro reads do not, to keep their cost.
- Tests cover round trips, files of the zstd command, limits, corrupt data, and the hash.

## Alternatives and Why Not?

- Make `wvlet.uni.io.codec` public: it exposes internals shaped for Parquet pages.
- Streaming, dictionaries, HTTP `Content-Encoding: zstd`, MPC1 blocks: separate decisions.
- A "Compression" docs page covering Gzip and Zstd, linked from the sidebar: a follow-up.
