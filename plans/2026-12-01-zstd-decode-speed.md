# Faster ZSTD decoding on the JVM

## Goals

- Cut the decode time of `Zstd.decompressInto`, which Parquet reads use, with no native library.
- Keep the output, the corrupt-input checks and the `wvlet.uni.io.Zstd` API unchanged, and stop `decompressInto` from writing past `expectedSize` in a reused buffer.

## Background

- The decoder ran at about half of zstd-jni's speed on TPC-H pages (lineitem level 1: 730 against 1640 MB/s), and slower on level 1 input than on level 3.
- Today `decompressInto` may write past `expectedSize` when the buffer is longer, by up to 15 bytes on valid input and more on bad input. The 2026-11-23 ADR recorded that as ZSTD's contract.
- Time split on 91 MB of real pages (timers around each part, ms, best of 25 rounds):

  | input | total | Huffman and other literals | tables | sequences | rest |
  |---|---|---|---|---|---|
  | lineitem, level 1 | 149 | 35 | 3.5 | 109 | 1.8 |
  | lineitem, level 3 | 135 | 12 | 3.0 | 120 | 0.7 |
  | lineitem, Uni level 3 | 151 | 42 | 2.9 | 105 | 0.7 |
  | orders, level 1 | 131 | 36 | 2.9 | 92 | 0.4 |
  | orders, level 3 | 113 | 11 | 2.8 | 99 | 0.3 |
  | partsupp, level 1 | 101 | 10 | 3.1 | 88 | 0.2 |
  | partsupp, level 3 | 120 | 3 | 3.1 | 113 | 0.2 |

- Why level 1 is slower: it leaves 10.6 MB of lineitem to Huffman coding, against 3.4 MB at level 3, and literals cost about 3.3 ns per Huffman byte at either level. Uni decodes the four streams of a block one after another, while zstd's design interleaves them. zstd-jni's own time split was not measured.
- Table building and tree reading are about 3% and are not worth attacking.
- Copies can't be timed apart from decoding in an out-of-order CPU, so they were estimated by removing them from the new loop: decoding gets 12-21% faster. The rest is the decode chain: three states, the bit position, and repeat offsets.
- PR 1033 and the 2026-11-20 plan found repeat-offset selects, locals and two-pass decoding no faster. They also tried merged refill checks per sequence. That kept the container, its consumed bits and its pointer, where this design has one bit position and reads the states from the low end; it was measured at +14-36% before the rest was added.

## Design

Lane: Express, with the merge held (the launch prompt says not to merge): a rewrite of two internal loops whose direction the user chose. Its one change in behaviour is the write limit, which the request asks for. No API changes.

- **Direction:** pure Scala only, by the user's choice. No native path is added here.
- **Language:** Scala. No new Java file is needed: the existing `Word8.java` already holds the one VarHandle load the loops use.
- **Huffman:** decode the four streams of a block interleaved in one loop, five symbols per stream for each reload. The table is one packed entry per index, so a symbol and its length come from one load.
- **Sequences:** the bit state is one integer, the count of unread bits. Each sequence does one 8-byte load and one check, and reads the states from the low end of the word, so they do not wait on the value fields. The cases the load does not cover (near the stream's start, the last sequence, more than 56 bits) go through a slower general read.
- **Method shape matters:** repeat-offset resolution and the copies move to their own methods, which keeps the loop's state in registers.
- **Write limit:** `FrameOutput` carries `expectedSize` for a fixed buffer. The growable one keeps its buffer's length, as `maxSize` needs.
- **Native safety:** `Word8` is unchecked there, so each load stays inside its own stream, and each stream must still end exactly at its start. The corrupt-input tests run on every platform.
- **Platforms:** one shared implementation. Scala.js and Native were measured before and after, and both got faster.
- **Shared helpers** (`WideCopy`, `Word8`, `Bytes`) do not change.
- **Tests:** sizes around the fast loops' ends, sequences over 56 bits, corrupt and oversized input, and untouched bytes past the output. The comparison with zstd-jni and the old decoder on every page, and on mutated input, runs in a throwaway harness.
- **Report:** before, after and zstd-jni per table and level, in the ADR and the PR.

## Alternatives and Why Not?

- **A zstd-jni path in the style of PR 1212:** a possible follow-up if the remaining gap matters; not in this PR.
- **Other loop shapes** were measured and dropped; the ADR lists them.
