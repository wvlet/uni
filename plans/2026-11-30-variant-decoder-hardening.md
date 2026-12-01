# Harden the Parquet VARIANT decoder

## Goals

- A corrupt VARIANT value fails with `ParquetException`. It never overflows the stack, allocates or runs far beyond its own length, or reads another row's bytes.
- Values the shredding spec calls invalid, with no valid reading of both columns, are rejected rather than half read.

## Background

- Files come from object stores and HTTP, so values are untrusted. `Variant.binary` recurses without a limit and checks reads only against the array that holds the whole column page.
- Reproduced on the JVM before the change: stack overflow at 2,000 levels (500 decodes), 2^20 values from 101 bytes, the next row's bytes as a string, a 100 MB array from 6 bytes, and `OutOfMemoryError` from a length of 2^31-1.
- On Scala.js even 500 levels overflowed on cold code, because `IndexedSeq.tabulate` adds frames per level. On Native a stack overflow can kill the process instead of throwing.
- A value's children are reached through offsets, and nothing stops two children from sharing bytes. Two elements per array, both pointing at the same next array, double the work at each level, so a depth limit alone still lets a few hundred bytes run forever.
- The encoding spec sets no depth. The apache/parquet-testing corpus rejects more than 500 levels, following parquet-java's JSON parser. `ParquetSchema` already limits schema depth to 128.
- The shredding spec says a non-object value has `value` or `typed_value`, but not both.

## Design

Lane: Express — the request supplies the diagnosis and each rejection; no API, credential, or access boundary changes. Merge is not authorized.

- Limit nesting to 500 objects and arrays, counted across shredded and binary levels. Too deep fails with `ParquetException`.
- Build arrays in a loop, which makes 500 levels safe: cold decoding then reaches about 2,000 levels on Node.js, 3,500 on Native, and 5,000 on the JVM.
- Give each binary value a byte budget equal to its length, and charge every header, offset list, and leaf to it before reading. Values that don't overlap never exceed it, so the bytes decoded are linear in the input. The budget bounds work and does not look for sharing: it rejects the corpus file with duplicate field offsets, but a value with as many unused bytes as shared ones still reads. The encoding spec calls values contiguous and self-contained but has no rule against shared offsets.
- A dictionary's names must lie in order, so overlapping names can't multiply either. This is checked when it is parsed, because rows and threads share a parsed dictionary.
- Check every read against the value's own end, with sizes in `Long`, instead of relying on array bounds. Scala.js only checks those in development builds.
- Reject a non-null `value` next to a non-null `typed_value` list or primitive. Objects still merge both.
- Leave schema-level errors and the `-INVALID` corpus files as they are.
- Tests: the corpus files, crafted values on all three platforms, consumers at depth 500, and a fuzz target for the decoder. Decode speed is measured before and after.

- Two costs stay, as they need valid values: names with colliding hashes slow the result `Map`, as for JSON objects, and a long name that many nested objects use is written each time it is packed.

## Alternatives and Why Not?

- **Check offsets for duplicates per object.** Costs a set or a sort per object, and misses overlap that isn't an exact duplicate.
- **An explicit stack.** Moves the overflow to every consumer, all of which recurse.
- **A configurable limit.** No one has asked for deeper values.
