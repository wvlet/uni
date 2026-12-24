# toString of deep VARIANT objects without a stack overflow

## Goals

- `toString` of a decoded value at `Variant.MaxDepth` fits in a default JVM thread, also before the JIT compiles it.

## Background

`VariantTest` failed once in CI with a `StackOverflowError` in `Map.toString`. Interpreted, 500 nested maps need 1,370 KB. JVM threads on Linux x64 have 1 MB, and CI uses that default. A Mac on ARM has 2 MB. The other consumers in the test need less than 700 KB.

## Design

- Lane: pre-approved by the user on 2026-12-23, so work proceeds.
- VARIANT objects are a `VariantObject`: a map over the same `VectorMap` or `TreeMap`, whose `toString` takes one method call per level.
- `Variant.MaxDepth` stays at 500.

## Alternatives and Why Not?

- Run the test with a larger stack: an application that logs such a value would still overflow.
- Lower `MaxDepth`: files that parquet-java reads would fail.
