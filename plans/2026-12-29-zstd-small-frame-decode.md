# Faster ZSTD decoding of small frames

## Goals

- Decode ZSTD frames of 1-4 KiB at least 1.3x faster, without slowing large pages.
- Keep the accepted and rejected inputs, the output, and the public API as they are.

## Background

- A 1 KiB frame took 2.5 times as long as with zstd-jni, and a 1 MiB chunk 1.5-1.8 times.
- Time of a 1 KiB frame (3.3-3.4 us, timers around each part):
  - 0.9-1.0 us: zeroing a literals buffer for the largest block (128 KiB), whatever the frame holds
  - 0.6-0.9 us: the Huffman table, including the FSE table of its weights
  - 0.5-0.7 us: FSE tables of the sequences, read one bit at a time and built in three arrays, then packed into a fourth
  - 0.4-0.8 us: the sequences themselves
- Building the predefined tables is at most 0.25 us of this, so caching them alone would not reach the goal.

## Design

Lane: Express: an internal change with a measured diagnosis, and no change in behaviour.

- **Literals buffer:** starts empty and grows to what a block needs. The frames of one call still share it. Nothing is kept between calls.
- **Predefined tables:** built once, in one object for each kind of code. Decoders only read them, so threads can share them.
- **FSE tables:** built straight into packed entries, one array for each table. The tables of Huffman weights use the same form.
- **Table descriptions:** read from one 4-byte load for each field.
- **Unknown output size:** the first buffer has the frame's stated size, so a single frame needs no copy at the end.
- **Sequence and Huffman loops:** unchanged.

## Alternatives and Why Not?

- **Reusing buffers between calls:** needs a pool or thread locals that keep memory alive. Uni leaves pools to the application.
- **Direct stores for short Huffman codes, a separate spread loop for tables without rare symbols, one bit position for the weights:** no gain in 5 JVM runs, and slower when combined.
- **Match copies of up to 32 bytes in one step:** 2% faster at best when several decoders share a JVM; another form was 8-14% slower at 4 KiB and up with one decoder per JVM. Loops for longer matches made JSON 5-16% slower.
- **Huffman table entries of 2 bytes instead of 4:** no change.
