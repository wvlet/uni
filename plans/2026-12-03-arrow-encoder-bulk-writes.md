# Bulk writes in the Arrow IPC encoder

## Goals

- Cut the host time of `BatchEncoder` for fixed-width columns, which a wvlet GPU profile put at 18% of a Parquet-to-cuDF load (SF10 TPC-H lineitem and orders).
- Keep the output bytes identical, then release Uni so wvlet can drop its local snapshot.

## Background

- Every value goes through `ByteBuf.writeIntLE` / `writeLongLE`, each with its own capacity check and length update; decimals go through `writeDecimal`, one call per value.
- Column vectors hold `Array[Int]` / `Array[Long]` / `Array[Float]` / `Array[Double]`, whose little-endian bytes already equal the Arrow buffer, null slots included (Arrow allows any value under a null).
- Each platform already has bulk little-endian copies (`ByteBuffer` views on the JVM, `memcpy` on Native, loops on Scala.js), for reads in `io.codec.LittleEndian` and for both directions in the canvas `HeapBytes`.

## Design

Lane: Express — an internal speedup with byte-identical output, no API change; release authorized in the launch prompt.

- `ByteBuf` gains bulk writers for int, long, float, and double arrays (one capacity check, then the platform's bulk copy), and a `reserve(n)` that appends n bytes for a tight loop to fill.
- Bulk copies: int32, date, int64, timestamps, float, double, INT96 nanos, decimal32 from ints, decimal64 from longs, and offsets that start at 0.
- One `reserve` and a tight loop: int8/int16, decimal32 from longs, decimal64/128 from ints, decimal128 from longs (sign extension), offsets with a base, validity and boolean bitmaps, intervals.
- No per-column tuples or other boxing in `leaf`.
- Tests: a round trip per fixed-width type with nulls and 64-byte alignment, checked against the reader and against bytes from the per-value path.
- Timing: a test-side benchmark on 10M-row columns, old path against new path in one JVM; numbers go in the PR.

## Alternatives and Why Not?

- **Reuse canvas `HeapBytes`.** It is package-private Java on the JVM; adding the put side to `io.codec.LittleEndian` keeps `ByteBuf` in its own package.
- **Write column arrays straight into the body with no copy.** The IPC body must be one contiguous buffer per message; a copy per buffer is the floor.
