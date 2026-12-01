# LZ4 on the JVM: carry the next token

## Status

Accepted (2026-12-01)

## Context

`Lz4.decompressInto` decodes LZ4_RAW Parquet pages, Hadoop-framed LZ4 pages, and LZ4 frames. It ran at about 0.4x of aircompressor 2.0.2's decoder (Java with `Unsafe`) on TPC-H SF10 pages. Those hold 9-10 output bytes per sequence: about 98% of literal runs are 4 bytes or shorter, about 98% of matches are 18 bytes or shorter, and almost no offset is under 8.

## Decision

- On the JVM, `Lz4Loop.run` (Scala, in `uni/.jvm`) decodes most of a block, and the shared checked decoder finishes it and decodes or rejects every sequence the loop stops at. `Lz4Loop.enabled` is a compile-time constant, false on Scala.js and Scala Native, which keep the checked decoder alone.
- One 8-byte load holds a token, up to 4 literals, the match offset, and the next token. The loop carries that next token over, so its position does not wait on its own load. Loading each token from memory is a chain of about 11 cycles per sequence in C2's code, and was the limit.
- Runs of 5-14 literals share the same body, with the offset and the next token loaded from after the literals. All other valid sequences are decoded in `rareSequence`, outside the body.
- The loop is plain Scala over `Word8` and `WideCopy`, which did not change.

## Consequences

- One thread, Apple M5 Pro, JDK 25, old, new, and aircompressor alternated in one JVM, at a machine load of 5-18: 2.5x-2.8x the old decoder on lineitem, orders, and partsupp. By best round, 18 of 18 JVMs (6 per table) ran at 3.8-4.0 GB/s, 1.03x-1.10x of aircompressor.
- Java and `Unsafe` versions of the same loop gave nothing over the Scala one, so a shape that fits C2 matters more than the language or bounds checks.
- `rareSequence` must stay over 325 bytecodes (C2's FreqInlineSize). At 319, C2 inlined it into the loop in some JVMs, and orders then ran at 2.2 GB/s instead of 4.0 and lineitem at 3.3-3.4, varying by JVM run. Check this with several JVMs, not only several rounds.
- Measured and not worth repeating:
  - Loading each token from memory: 2.5-3.0 GB/s on lineitem against 3.4-3.9.
  - One combined test instead of separate branches: up to 1.5x slower on partsupp.
  - Taking only 4 literals or fewer in the body: 27% slower on pages of 6-14 literals per sequence.
  - `System.arraycopy` for matches from 64 bytes: 24% slower at 100 bytes, and no gain at 256. From 512 bytes it helps.
  - An `inline def` of the match copy over `Word8`: scalac 3.9 crashes ("Unknown name ... Word8$").
- Slower than the old decoder: matches of exactly 256 bytes at offsets over 512 (0.8x), matches of 30-59 bytes (0.87x), and 150-byte incompressible blocks (about 4 ns per block, to enter the loop and leave it).
- Behind aircompressor: short runs of one byte (0.6x) and text (0.8x).
- A single stream at parity was possible here and not for Snappy (`2026-11-24-snappy-jvm-window-loop.md`) since every LZ4 sequence has the same form, so there is no tag kind to mispredict.
- `Lz4DecodeTest` covers the loop's limits. Each bound in it was removed or moved to check that a test fails, but for two that change no output: the negative match length check in `rareSequence` (the loop stops there without it), and the offset of 32 for its 32-byte steps (8 is enough).
