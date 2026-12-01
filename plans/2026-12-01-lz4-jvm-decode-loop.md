# Faster LZ4 block decoding on the JVM

## Goals

- Bring `Lz4.decompressInto` as close as practical to aircompressor's LZ4 decoder on the JVM (it ran at about 0.4x), without `Unsafe` and without a new dependency.
- Pure Scala first, as the user directed. A native library is not part of this change.

## Background

- LZ4_RAW Parquet pages, `Lz4Hadoop`, and `Lz4Frame` (Arrow IPC) all decode through this one function, so all of them get the change. Scala.js and Scala Native share its source.
- Measured pages: slices of TPC-H SF10 `lineitem` (6.0M rows), `orders` (1.5M), and `partsupp` (0.8M), recompressed with aircompressor's LZ4. They hold about 9-10 output bytes per sequence; about 98% of literal runs are 4 bytes or shorter; about 98% of matches are 18 bytes or shorter; almost no offset is under 8.
- The same loop in Scala, in Java, and in Java with `Unsafe` ran at the same speed within noise, for the first loop and for the one chosen. The gap is the shape of the loop, not `Unsafe`.
- In that first loop, C2's code finds the next sequence through a chain of about 11 cycles: address, load, literal length, position.

## Design

Lane: Express — an internal speedup plus one corrupt-input fix, with no always-gate area. The launch prompt says "Do not merge", so merging is held.

- A JVM-only loop, `Lz4Loop`, in Scala over the existing `Word8` helpers; no new Java file was needed, and no shared helper changes. The earlier decoder finishes the last bytes and every sequence the loop stops at, corrupt ones included, so error behaviour stays in one place.
- One 8-byte load holds the token, up to 4 literal bytes, the match offset, and the next sequence's token. Carrying that token to the next step means its position does not wait on its own load.
- Common sequences (up to 14 literal bytes, match up to 18 bytes, offset of 8 or more) share one body of 8- and 24-byte moves, inside input and output limits. Runs of 5-14 literals load the offset and next token from memory; without that, pages full of such runs were slower than before. Every other valid sequence is decoded in a separate method without leaving the loop.
- Scala.js and Scala Native keep the earlier decoder, behind a compile-time constant. The only addition there is one compare per match (the overflow check below).
- One fix on all platforms: a match length that overflows when 4 is added is rejected with `CodecException`.
- Tests cover short runs, overlapping offsets, truncation at every position, bad offsets, and dirty buffers, in shared code. The benchmark checks every measured page against the bytes aircompressor compressed.

## Alternatives and Why Not?

- **Java loop (as `SnappyLoop`).** Same speed as Scala over `Word8`.
- **`Unsafe`.** No gain with the same shape, and ruled out by the request.
- **Load each token from memory.** 2.5-3.0 GB/s: the 11-cycle chain limits it.
- **Native LZ4 library.** Out of scope; only a possible follow-up.
