# ZSTD decoder: four Huffman streams at once, and one load per sequence

## Status

Accepted (2026-12-01)

Supersedes one line of [`2026-11-23-snappy-decoder-loop-and-string-buffer-sizing.md`](2026-11-23-snappy-decoder-loop-and-string-buffer-sizing.md): ZSTD's `decompressInto` no longer writes into the slack of a reused buffer.

## Context

Uni's ZSTD decoder ran at about half of zstd-jni's speed on the JVM, and Parquet reads have no native path for it. On TPC-H SF10 pages, 70-95% of the time was the sequence loop (10-14 ns per sequence) and up to 28% Huffman literals (about 3.3 ns a byte). Table building was about 3%. Level 1 input was slower than level 3 because it leaves about three times as many bytes to Huffman coding.

## Decision

- The code stays shared Scala for all platforms, with no native path and no Java beyond the existing `Word8`.
- `ZstdHuffman.decodeFast4` decodes the four streams of a block in one loop. A stream's next symbol waits on the one before it, so one stream leaves most of the CPU idle. A load of 8 bytes serves 5 symbols (at most 7 + 5 * 11 bits), and a table entry holds the symbol and its length together.
- `ZstdSequences.decode` keeps one number for the bit position, the count of unread bits. One 8-byte load and one check cover a whole sequence; the bits of all its fields are summed by adding the three packed entries. The state bits are the last ones, so they are taken from the low end and the next states don't wait for the value fields. `SequenceReader` reads the rest one sequence at a time: the last one, those near the stream's start, and those of more than 56 bits.
- `decompressInto` writes nothing at or past `expectedSize`. The growable output keeps the buffer's length as its limit, since `maxSize` is checked after each block.

## Consequences

- JVM, MB/s of output, best of 25 rounds, the median of three JVM runs with the decoders alternated round by round (Apple M5 Pro, JDK 25, one thread, about 91 MB of raw pages per table):

  | table, input | before | after | zstd-jni | after / before | after / zstd-jni |
  |---|---|---|---|---|---|
  | lineitem, level 1 | 729 | 1405 | 1638 | 1.93x | 86% |
  | lineitem, level 3 | 812 | 1376 | 1548 | 1.69x | 89% |
  | lineitem, Uni level 3 | 754 | 1358 | 1551 | 1.80x | 88% |
  | orders, level 1 | 780 | 1383 | 1594 | 1.77x | 87% |
  | orders, level 3 | 929 | 1448 | 1630 | 1.56x | 89% |
  | orders, Uni level 3 | 841 | 1416 | 1629 | 1.68x | 87% |
  | partsupp, level 1 | 1003 | 1537 | 1751 | 1.53x | 88% |
  | partsupp, level 3 | 1048 | 1559 | 1815 | 1.49x | 86% |
  | partsupp, Uni level 3 | 1008 | 1505 | 1789 | 1.49x | 84% |

- Parity with zstd-jni is not reached on any of them; 10-16% is left.
- Scala Native 0.5 (releaseFull), level 1 pages, best times: lineitem 22.4 -> 14.1 ms, orders 41.3 -> 26.2 ms. Scala.js (Node 24, fullLinkJS, best of 9 runs): 4-13% less time on lineitem and orders at levels 1 and 3.
- The sequence loop's speed depends on the method's shape in ways that inlining does not explain: C2 inlines `resolveOffset` and `copySequence` either way. Written out in the loop, they cost 10-20%. Sharing the wide copy with the rare path costs about 5%, moving the inner loop to a method of its own 25-30%, and swapping the first two tests of the loop condition moved the speed by about 10%, up or down depending on the rest. Re-measure on several JVM runs after any edit, and on more than one table.
- Measured on earlier versions of the new sequence loop and not worth repeating: repeat offsets by masks or a small table, and repeat offsets in locals (0-16% slower); a total-bits field in the entries and masked table indexes (0-7% slower); one combined test for both copies (no gain).
- Removing the copies from the first version of the loop altogether made decoding 12-21% faster (best times, levels 1 and 3), so the copies are not the bulk of what is left.
- The 2026-11-20 plan found "merged refill checks per sequence" no faster. That attempt kept the container, its consumed bits and its pointer; the gain here comes with a single bit position and with states read from the low end.
- A zstd-jni path in the style of `SnappyJava` remains possible. It could gain at most the 10-16% above.
