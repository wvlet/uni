# ADR: Minimal dependencies

Date: 2026-12-01

## Context

Uni covers ground that applications usually fill with many libraries: JSON and MessagePack, HTTP and RPC, compression codecs, Parquet, Iceberg and Delta, object storage, LLM vendor APIs, and telemetry. Each has a well-known library on the JVM (Jackson, snappy-java, zstd-jni, parquet-hadoop, the AWS, GCS, and Azure SDKs, the OpenTelemetry SDK). Using them would be faster to write, but most are JVM-only, and each one brings its own transitive dependencies and version conflicts into every application that uses Uni.

## Decision

- On the JVM, `uni-core` and `uni` depend only on the Scala library, and `uni-test` adds only the test-runner interfaces (sbt test-interface, JUnit Platform). On Scala.js and Scala Native they add only the shims that fill gaps in the platform's Java library (java.time, SecureRandom, DOM, a macrotask executor) and, on Native, the system's libcurl and zlib.
- Features are written in pure Scala so that they run the same on all three platforms: codecs, storage clients, request signing, and vendor API clients.
- A native library is an opt-in speedup, never a requirement: snappy-java is `Provided` and used only when the application adds it.
- A module splits from `uni` only to isolate an outside dependency, as `uni-netty` does for Netty. A feature without one goes in `uni`, since the Scala.js and Native linkers drop code an application doesn't use.

## Consequences

- Adding a library to `uni-core`, `uni`, or `uni-test`, or a new module that exists only to hold a feature, needs a reason that overrides this record.
- Uni maintains code that others get from libraries, such as protocol clients and codecs, and must test it against them (for example the Parquet, Iceberg, and codec cross-checks against DuckDB, pyarrow, and snappy-java).
- Some pure-Scala paths are slower than native libraries on the JVM; the opt-in native path covers the cases where that matters.
