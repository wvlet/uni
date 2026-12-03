# Make Canvas fast enough for query processing

## Goals

- A query engine (Wvlet) should be able to keep column data in a `Canvas` and read it in inner loops without paying more than a primitive array would.
- Moving a column of values between a canvas and a primitive array should cost a memory copy, not one call per value.

## Background

- Measured on JDK 25, 1 MB canvas, ns per value: off-heap (FFM) per-value reads already match hand-written `MemorySegment` code (0.23, same as summing a `long[]`).
- Heap canvases (`Canvas.newCanvas`, `Canvas.wrap`) assembled each value byte by byte: 0.70 (`readInt`) and 0.94 (`readLong`), 3–4x slower than off-heap.
- `Canvas` has no typed bulk copy, so filling an `Array[Long]` from a page buffer means a loop of `readLong` calls.
- `wvlet.uni.io.codec` already solves the heap side for Parquet with Java helpers (`Word8`, `LittleEndian`) because Scala boxes `VarHandle.get`.
- Pools, budgets, and spilling stay in the engine, not in Uni (PR #1219).

## Design

Lane: Standard — adds public methods to `Canvas`.

- JVM heap canvases read and write whole values through byte-array view `VarHandle`s in a small Java helper, as `Word8` does. Scala.js and Native keep byte-by-byte per-value access (no regression, no new risk).
- Add bulk typed copies to `Canvas`: `readShorts/Ints/Longs/Floats/Doubles` into a primitive array and matching `write*` from one, same `(offset, array, arrayOffset, length)` shape as `readBytes`; `length` counts values.
  - Little-endian like every other `Canvas` method; ranges checked; off-heap canvases throw `IllegalStateException` after `close()`.
  - JVM off-heap: `MemorySegment.copy` with the value layout. JVM heap: `ByteBuffer` views (no allocation per call after warm-up; escape analysis removes them). Native: `memcpy` for heap and off-heap on little-endian machines. Scala.js: a per-value loop.
- Results, ns/value, minimum (maximum) of 6 JVMs:
  - Heap per-value: `readInt` 0.30 (0.41), `readLong` 0.28 (0.36), `writeLong` 0.27 (0.42); before: 0.70, 0.94, 0.69 in one JVM.
  - Bulk, one 1 MB copy: 0.05–0.11 on heap and off-heap.
  - Bulk in 1,024-value batches: 0.13–0.16, the same as raw `MemorySegment.copy` (0.15) and a `VarHandle` loop (0.15), so the fixed cost per call is inherent, not Uni's.
- Tests cover round trips at unaligned offsets inside slices, range errors, zero-length copies, and closed canvases, on JVM, Scala.js, and Native. A JVM `CanvasAccessBench` keeps the numbers reproducible.

## Alternatives and Why Not?

- **Unchecked (no bounds check) accessors.** Breaks the "every access is checked" contract for little gain: off-heap checked access already matches raw `MemorySegment`.
- **Typed views (`asLongs: LongCanvas`).** More API surface; bulk copies cover the column-move case.
- **Native per-value fast path (drop the per-access open check).** Not measured yet; leave for a follow-up with numbers.
- **Wrap direct or memory-mapped `ByteBuffer`s** (`MemorySegment.ofBuffer`). Would let an engine read mmap'd file pages without a copy; a separate feature, not a speed-up of the existing interface.
