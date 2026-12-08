# Two-tag JVM Snappy decode loop

## Goals

- Speed up Uni's pure-JVM Snappy decoder (`SnappyLoop`) on columnar Parquet data without adding dependencies or `sun.misc.Unsafe`, closing most of the remaining gap to native `snappy-java`.
- Keep identical decoded output, error behavior, and write-limit guarantees (`expectedSize`) on every input.

## Background

- The current `SnappyLoop` decodes one tag per iteration from a two-register `(lo, hi)` window, reaching ~2.3–2.6 GB/s on TPC-H SF10 pages (~61–68% of `snappy-java`).
- Its floor is set by the per-tag window shift chain (~1.83 ns/tag), plus per-tag `hi` loads, limit checks, and safepoint polls.
- Across TPC-H SF10 pages (`part`, `customer`, `partsupp`, `orders`), 90–99% of tags are 2 or 3 input bytes (`lit-1`, `lit-2`, `copy-1`, `copy-2 <= 16`). Most remaining exits are `copy2` of 17–32 bytes (up to 5.2% of tags) and `lit` of 3–16 bytes, which previously went through the non-inlined `rareTag` call.

## Design

Lane: Express — an internal JVM decoder optimization with no public API or behavior change and no always-gate area touched.

- Decode two 2/3-byte tags per inner-loop iteration out of `lo` before merging `hi` once, carrying the pre-merge `t` value into the next iteration so `tag0` starts without waiting on the `hi` merge.
- Compute each tag's 2-vs-3-byte shift (`0` or `8` bits) via `Integer.rotateRight(0xa2a2a2a2, tag) & 8`, avoiding a dependency on the `TAGS` table load.
- Raise `OUTPUT_MARGIN` from 24 to 40 so two consecutive inner-loop tags never write at or past `limit`.
- Handle `lit 3..16` and `copy2 17..32` (`offset >= 8`) inline in the outer loop on inner-loop exit, keeping the inner loop branch-free while avoiding `rareTag` call overhead on ~90% of exits.
- Widen short-offset copies (`offset < 8`, `len > 8`) in `rareTag` after repeating the first 8 bytes byte-by-byte, using the smallest multiple of `offset` that is at least 8; keep `rareTag` above C2's 325-bytecode `FreqInlineSize` so C2 never inlines it into `run`.
- Update `design/performance.md` to reflect the new ~80–90% ratio against `snappy-java` (replacing the stale two-thirds figure).
- Existing `SnappyDecodeTest`, `SnappyJavaTest`, `CodecFuzzTest`, `DecodeIntoTest`, `WideCopyTest`, and `ParquetFuzzTest` cover all tag forms, offsets 1–64, write-limit sentinels, and corrupt inputs; benchmarked across 6 separate JVMs on TPC-H SF10, TPC-DS SF10, and synthetic inputs, and confirmed with `-XX:CompileCommand=dontinline,wvlet.uni.io.codec.SnappyLoop::rareTag`.

## Alternatives and Why Not?

- **Handle `copy2 17..32` via a branch inside the inner loop.** Adds a branch and extra register pressure to the inner loop, running ~10–15% slower on both `part` and `customer` than handling it inline in the outer loop.
- **Blend literal bytes in registers instead of the third store.** Slightly slower on all tested tables because the blend waits on the copy load and extends live ranges.
- **Unroll 3 or 4 tags per iteration or move the inner loop to a separate leaf method.** Exceeds ARM64 register capacity under C2 and triggers stack-spill cascades (10–40% slower).
- **Read tag length from `TAGS` instead of `rotateRight`.** Puts the 4-cycle table load on the loop-carried shift chain (~27–31% slower).
