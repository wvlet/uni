# Platforms: Scala.js and Scala Native

This page owns the traps of shared code that compiles everywhere but fails on one platform, and the CI jobs that catch them. Module layout is in [Build and compiler](build.md).

## Scala.js

- Numbers are JS numbers: `(0: Any) match { case f: Float => }` matches an `Int`, and an integral `Double` matches `case i: Int`. When a value is stored as `Any`, branch on a type you already know (a Parquet `PhysicalType`, a schema, a Weaver), not on its runtime class.
- scalajs-java-time has no `LocalTime.parse`. Shared code that calls it fails at link time, in unrelated suites. Use `PrimitiveWeaver.parseLocalTime`, and run a Scala.js `testOnly` before using any other `java.time` parse method in shared code.
- `SecureRandom.getInstance` never falls back to `scala.util.Random`: without a crypto source, the first draw throws `UnsupportedOperationException`. `java.security.SecureRandom` throws in its constructor, so open it lazily (`JSSecureRandom`), or loading `ULID` or `NanoId` would fail for code that only parses IDs.
- `System.arraycopy` on `Array[Byte]` allocates a typed-array view per call. In per-value hot paths, copy runs of up to 32 bytes with a loop, or read the buffer in place.
- Cold code has the smallest stack: a recursive decoder that passes warm can overflow on its first call. Test a depth limit with one first call in a fresh process on every platform. `toString` of Scala's nested maps is the deepest consumer: interpreted, 500 levels need 1.4 MB, and JVM threads on Linux x64 have 1 MB. CI runs with that default, since `JVM_OPTS` replaces the `-Xss2m` of `./sbt`. A limit on depth alone does not bound offset-based formats whose children share bytes; also charge a byte budget.

## Scala Native

- The C shims under `uni/.native/src/main/resources/scala-native/` compile as strict C99 on Linux, so POSIX extras that need a feature macro (`clock_gettime`, `CLOCK_MONOTONIC`) are undeclared. macOS accepts them. Keep clocks in Scala; check with `clang -std=c99 -Werror=implicit-function-declaration -fsyntax-only <file>`.
- javalib has no `SecureRandom`, so `UUID.randomUUID()` in shared code fails the Native link only. Use `wvlet.uni.util.UUIDv4.newUUID()`. Don't define `java.security.SecureRandom` in uni: a `java.*` class from a library silently shadows or clashes with javalib's once it ships one.
- `String.substring` shares its parent's char array, so a short string kept from a large text keeps the whole text in memory. A parser that hands out fields copies them, as `CSVParser` does with `String(chars, start, length)`.
- `java.time` and `java.util.Formatter` are far slower than on the JVM. In hot paths, format dates directly; profile Native with macOS `sample <pid>`, since JVM profiles don't show this.
- A `Ptr[Long]` load assumes 8-byte alignment. For an unaligned word read, load the two aligned words and shift them together with `runtime.Intrinsics`, as Native `Word8` does.
- On Windows, Scala Native quotes an argument containing `"` as `\"`, which `cmd.exe` rejects. Pass a command line through an environment variable that `cmd /C %VAR%` expands, as `AwsProfiles` does for `credential_process`.
- `IOPath.isWindows` and `IOPath.separator` are set by the platform `FileSystem` on its first use. Code that branches on them must touch `FileSystem` first (`ParquetDataset.isWindows` does).
- Servers need Scala Native 0.5.13+ on Immix: earlier Immix could corrupt live objects under concurrent allocation (scala-native#5046, #5160), and the server runs handlers on worker threads. Uncapped Immix grows far past live data (266 MB RSS on 18 cores in `examples/rpc-native/bench`, 74 MB with a 64 MB cap), so the docs and examples cap the heap. For apps on Boehm, Uni sets one marker thread (`GC_MARKERS`) and a 16 MB initial Native server heap (`GC_INITIAL_HEAP_SIZE`).
- The HTTP client looks up `curl_easy_setopt` and `curl_easy_getinfo` at run time (`uni_curl_shim`), not through an `extern`, so `@link("curl")` rides on `CurlBindings` alone and Native projects that never reach the client link without libcurl (PR #636). The cost is that a statically linked libcurl fails on the first request.
- `FileSystem.tryLock` calls `fcntl(F_SETLK)` and `LockFileEx` itself (`NativeFileLock`). javalib 0.5.13's `FileChannel.tryLock` throws the same `IOException` for a held lock and a real error on POSIX, and waits on Windows. Keep `fcntl`, not `flock`: the JVM locks with `fcntl`, and Linux keeps the two kinds apart, so a JVM process and a native process would both get the lock. `FileLockTest` checks this against a JVM in another process.
- javalib's `java.io.File` makes one system call per method (`exists`, `isFile`, `length`, `lastModified` each `stat` again), and `lastModified` drops the sub-second part. `FileSystem.info` and `listInfo` read one `lstat` and take the time from `st_mtim`; keep `java.io.File` for the Windows branch of `info` only.
- On Windows, javalib's `File.canRead` and `canWrite` read the security descriptor and impersonate the user, and `File.list` calls `canRead` for the folder. `FileSystem.info` and `list` pay for that on every path. To list many files with their sizes, use `listInfo`, which makes no access check.
- On Windows, Scala Native 0.5.13 corrupts the heap (0xc0000374) or hangs when two threads print stack traces at once: it called the single-threaded `dbghelp` without a lock. 0.5.14 no longer uses `dbghelp`. Don't go back to an earlier version for a Windows build.
- LLVM 20 to 23 can turn valid IR into a function that uses another function's instruction, in GVN's load PRE ([llvm-project#211169](https://github.com/llvm/llvm-project/pull/211169), not in 23.1.8). The IR of Scala Native 0.5.14 triggers it in the full-LTO link of `examples/rpc-native` on Linux, so its build passes `-enable-load-pre=false` to the linker. GNU ld then only says "Segmentation fault"; link with `-fuse-ld=lld` to get LLVM's verifier message. Pull requests link without LTO, so dispatch the full CI after a Scala Native or LLVM update.

## Links in folder trees

- Recursive listings and watches report links and Windows junctions, but don't enter them, on every platform. `File.isDirectory` and `Files.isDirectory` follow links, and `Files.walkFileTree` enters junctions, so check the type of the entry itself. The path given by the caller may be a link, and is followed.

## CI jobs

- PRs run the Windows Native job only when `.native` sources, C files, `project/`, `test.yml`, or one of the shared files listed in the `native` filter of `.github/workflows/test.yml` changes. For other shared code that shells out, handles paths, or does anything Windows-specific, dispatch it on the branch: `gh workflow run test.yml --ref <branch>`.
- The Native test binary is a slow debug build, and the JVM job already runs shared checks in full. Trim them on Native with `isScalaNative` (fewer samples, or skip) rather than splitting the Native job, since every split job would compile `uni` again.
