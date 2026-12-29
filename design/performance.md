# Performance

This page owns how to measure a performance change and the JVM, Native, and Scala.js costs that profiles hide. The codec direction (pure Scala first, a native library only as an opt-in) is in [the minimal-dependencies ADR](../adr/2026-12-01-minimal-dependencies.md).

## Measuring

- Compare in one process: add a variant case that runs the old path next to the new one (as `examples/parquet-bench` does), rather than timing builds of two revisions, which drift with machine load by more than a 10% change.
- Warm the JIT for about 60 rounds; 20 rounds give misleading differences of ±10%. Check the machine's load (`uptime`) before timing, and report minimums of interleaved runs.
- C2 inlines a method below 325 bytecodes in some JVMs and not others, so one JVM can show a 1.8x difference with a normal-looking median. Repeat a final benchmark in 6 or more JVMs, confirm with `-XX:CompileCommand=dontinline`, and include synthetic inputs as well as TPC data.
- In a JVM that alternates several variants, the one warmed up first is often compiled early, from a thin profile, and can stay 10-15% slower than an identical copy (PR #1581). Include such a copy, shuffle the order in each JVM, and confirm with one variant per JVM, normalized by a native decoder: an application has only one decoder, so it gets that early compile.
- Benchmark Rx and other concurrent code with several threads on unrelated objects, each built on its own thread: a single-threaded run hides contention, and objects allocated together share cache lines.
- macOS exposes no hardware counters (`asprof` `event=cycles` fails), and CPU sampling there has skid. Measure hot loops by removing pieces in the same JVM, with counters of what the loop does, before trusting a profile.

## Profiling

- Profile a parquet-bench main under sbt by adding the agent to the setting `exampleParquetBench.jvm/run/javaOptions` (not the `exampleParquetBenchJVM` alias), with `event=cpu,...,collapsed`.
- Without hsdis, `-XX:CompileCommand=print,<class>.<method>` still prints C2 code as hex words; assemble them as `.inst` lines with clang and read them with `llvm-objdump -d`.
- On Scala.js, profile with `node --cpu-prof`; self time in an anonymous method on a typed-array prototype (such as `$ac_B`) belongs to its callers.

## Costs profiles hide

- A generic `A => Int` parameter boxes its result on every call (`Function1` is not specialized for `AnyRef` arguments); use a SAM trait.
- `LittleEndian.view` (behind `Bytes.intsLE` and the like) wraps a `ByteBuffer` on every call. Call the bulk decoders once per page, never per short run, and measure allocation (JFR `jdk.ObjectAllocationSample`) as well as time.
- C2 limits serial decoders whose next step depends on the current one: the pure Snappy decoder reaches about 80–90% of snappy-java on columnar pages, which is why `Snappy` still uses snappy-java when it is on the classpath. Interleaving independent streams pays in Huffman decoding (ZSTD), not in Snappy; profile before assuming the limit applies.
- For whole-row-group Parquet reads, the value buffers are reserved once per chunk, so their allocation is the cost of the output vectors; reducing it needs caller-owned output arrays.
- Off-heap `Canvas` on the JVM uses libc `malloc` (no zero-fill) only when the JVM runs with native access enabled, and falls back to a zero-filled `Arena` without a warning. On a 64 MB canvas, `malloc` takes about 20 µs and the zero-filled path about 1 ms (PR #1219). Closing a canvas costs about 20 µs at any size, because other threads must stop using the memory first, so hot paths hand out `slice`s of a few large canvases.
- TPC-H and TPC-DS data is written in key order, so page-level min/max prunes nothing in them; simulate pruning with SQL before building page skipping.
- Native server workers beyond the core count add latency, not throughput: on 2 cores (Immix, 16 connections), 2, 4, and 16 workers served the same requests per second at p99 0.7, 3.1, and 12.3 ms. Immix beat Boehm in rpc-native (24k vs 15k req/s on x86_64), since Boehm serves large objects under one global lock.
