# Harden decompressors and data readers against hostile input

## Goals

- Reading a file from an untrusted bucket must never take down the process. A tiny or crafted input should fail fast with the reader's own exception (`CodecException`, `ParquetException`, …). It should not allocate gigabytes, overflow the stack, spin for hours, or fail with a raw `NegativeArraySizeException`, AIOOBE, or NPE.
- Lock each fixed hole in with a test: a hand-built attack input per hole, plus property tests that bound allocation by input size.

## Background

- Existing defenses are good at memory safety:
  - Nightly mutation fuzzing (`CodecFuzzTest`, `ParquetFuzzTest`) checks that corrupt bytes throw the domain exception.
  - JVM wide reads go through bounds-checked VarHandles.
  - Arrow FlatBuffers, the Parquet schema, and Thrift structs have depth and size caps.
- Mutation fuzzing rarely finds resource exhaustion, because random bytes almost never produce a valid "declare 2 GiB" header. Three read-only audits found 25+ such holes. The main classes:
  - **Allocation from declared sizes.** Brotli output, Avro snappy preamble, Arrow compressed buffers, Parquet `num_values` and dictionary counts.
  - **No output cap.** gzip/DEFLATE run until done and check the size afterwards. gzip with many members, and LZ4 with many frames, reallocate per member or frame.
  - **Unbounded recursion.** Thrift containers (`0x19` repeated), Avro schemas and values, msgpack, and XML. `StackOverflowError` escapes `NonFatal` and can kill a Native process.
  - **Infinite counts.** An Avro block of zero-width records; Parquet with no leaf columns and `num_rows = 2^62`.
  - **Integer overflow in range checks.** `start + len` in Parquet chunk ranges, MPC1 block sizes, the Iceberg deletion-vector offset.
  - **Paths in metadata.** Delta/Iceberg `..` segments. A catalog-chosen S3 endpoint may receive ambient AWS credentials; this one still needs checking.

## Design

Lane: Standard. The work touches a security boundary, and the user's request ("fill the security hole as much as possible", auto-merge allowed) approves that scope.

- **Principle: bound by input, then by option.** Every allocation driven by a declared size is checked against what the input bytes can encode: the format's maximum ratio times the input length. That is the reader's default. Where valid data can legitimately amplify (zstd RLE, Parquet RLE levels, DELTA), a reader option caps the decoded bytes. The default is generous (about 1–2 GiB per column chunk) so no real file breaks.
- **Grow, don't preallocate.** Decoders start their output small and grow toward the declared size, so a lie costs at most what the input really produces.
- **Depth limits everywhere we recurse on input.** Each limit throws the domain exception before the stack is in danger. Defaults match peers: Thrift containers 64, Avro 128, msgpack/XML 512.
- **Overflow-safe range checks.** One shared form, `length > size - offset` with non-negative operands, replaces `offset + length > size` at every entry point. On Scala Native this is defense in depth, because pointer reads there are unchecked.
- **Three parallel PRs, split by area so they don't conflict:**
  1. **Codecs** (this session): output caps for Inflate/gzip (shared buffer across members), Brotli lazy growth, LZ4 frame block reuse with an early size check, zstd frame-size peek, range checks at decoder entry points, and Brotli zero-progress commands. Also the codec call sites in Parquet `Codecs`, Arrow, Avro, MPC1, and Iceberg metadata.
  2. **Parquet reader** (new session):
     - Thrift container depth.
     - Plausibility checks before `reserveValues` and the dictionary `numValues`.
     - A `maxDecodedBytes` budget, which also covers DELTA_BYTE_ARRAY.
     - Chunk ranges checked against the file size.
     - Capped empty-schema rows.
  3. **Other readers** (new session):
     - Avro: block count bound and depth.
     - msgpack: depth and checked skip.
     - XML: depth and end of input.
     - MPC1: block-size overflow.
     - Iceberg deletion vectors: ordered keys, a cap of `record_count`, and the offset overflow.
     - Delta/Iceberg: reject `.`/`..` path segments.
     - The REST catalog endpoint vs ambient credentials: verify first, and fix only if the leak is real.
- **Tests.** Each hole gets a regression test with the crafted attack input. Property tests (`forAll`) cover two claims:
  - Each decoder's peak output allocation stays within `ratio × input + constant` on random and adversarial headers.
  - Valid round trips still pass.
  New `*FuzzTest` targets join the nightly fuzz run.
- **Lean.** `UniSpec/DecodeBounds.lean` proves that the shared check agrees with the mathematical bound under 32- and 64-bit wraparound, and that the naive `offset + length` form does not. It generates edge cases that a Scala test replays on JVM, JS, and Native.

## Alternatives and Why Not?

- **One big PR.** It touches 30+ files across three areas, so it would be slow to review and quick to conflict. Splitting by area lets three sessions run in parallel.
- **Only a global memory budget, no per-decoder bounds.** A budget catches the symptom late, after the allocation was requested, and doesn't stop the CPU burn from gzip with many members.
- **Catching `OutOfMemoryError`/`StackOverflowError` and rethrowing.** It isn't reliable on Native or JS, and the heap or stack may already be poisoned by then.
