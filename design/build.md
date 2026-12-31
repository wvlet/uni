# Build and compiler

This page owns how Uni's modules are laid out, the settings a new module needs, and the Scala 3 compiler traps that only show in some builds. Which dependencies a module may take is recorded in [the minimal-dependencies ADR](../adr/2026-12-01-minimal-dependencies.md). Platform-specific traps are in [Platforms](platforms.md).

## Modules

- Platform `<Area>Compat` objects only provide values (`val` or `def`) that shared code reads. Never have a Compat object's class initialization write into a shared object: the Scala.js linker may drop the code that triggers it, or reorder the init cycle.
- A new cross-built module with a published JVM artifact adds `minimizeJavadoc` to its `.jsSettings` and `.nativeSettings`, to stay within Maven Central's size limit per organization. A JS-only or Native-only module keeps its full Scaladoc.
- Code in `wvlet.uni.ui` adds no `@JSExportTopLevel`, so applications that don't use the components link none of them.

## sbt plugins

- `sbt-uni` doesn't depend on Uni, since the Scala of sbt's metabuild may be older than the one Uni is built with. Client and OpenAPI generation fork a JVM instead. The client generator runs the Uni release in the app's `libraryDependencies` (or `uniHttpCodegenVersion`), so generated clients match the app's Uni. Don't call Uni classes from the plugin itself.
- CI runs `./sbt` or `../sbt`, never `sbt/setup-sbt`. Its `sbt` leaves a server running that still changes files when the job ends, and its post step then hashes `**/*.sbt` and fails a job whose tests passed.
- `minimizeScaladoc` patches `scripts/ux.js` in the jar with the side-menu link fix of [scala/scala3#27403](https://github.com/scala/scala3/pull/27403) (Scaladoc up to 3.10 breaks the links when docs aren't served from the host root, as on javadoc.io), and warns once a Scaladoc version no longer needs the patch.

## CI dependency cache

- Linux jobs restore one shared Coursier cache (`.github/actions/sbt-deps`, after `sbt-launcher`) and never save it. The "sbt dependencies" workflow fills it on `main`, with the commands in `.github/scripts/fill-sbt-deps.sh` and, for the scripted tests of `sbt-plugins/`, `fill-scripted-deps.sh`. Don't use setup-java's `cache: sbt`: every job shares its key, and the first to finish saves a cache without the other jobs' dependencies, which then come from Maven Central on every run and fail with HTTP 429. It also saves from pull requests, and restores nothing after a build edit.
- The Scala Native (Windows) job saves the Windows cache, on `main` only.
- The key hashes the lines of the build files that can change a dependency (`.github/scripts/sbt-deps-key.sh`), so that other edits store no new copy. A build file that names a dependency in another way needs a wider pattern there.
- sbt doesn't log its downloads. The CI step "List the dependencies missing from the cache" does; for an unchanged build it must say 0. If it lists files, add the command that resolves them to one of those scripts, or, for Scala 3 (Windows), to the fill step of the Scala Native (Windows) job.
- GitHub keeps 10 GB of caches per repository and evicts the least recently used, so check `gh api repos/wvlet/uni/actions/cache/usage` before adding a cache, and save large ones only when `github.ref` is `refs/heads/main`: a dispatched run on a branch saves too.

## Compiler traps

- Scala compiles `VarHandle.get(arr, i)` with an `Object` result, so every load boxes, even with `.asInstanceOf[Long]`. Keep `VarHandle` access in a small Java class with exact signatures, as `uni/.jvm/src/main/java/wvlet/uni/io/codec/Word8.java` does.
- An `inline def` must not call that Java `Word8` directly: the backend crashes with "Unknown name while collecting nested classes: ...Word8$". Call it from a plain `def`; C2 inlines it anyway.
- An `inline def` must not construct a case class (or call a companion `apply`) from another package: it compiles, then fails at run time with `NoClassDefFoundError` naming the package. Route the call through a plain `def`.
- After editing a macro, clean the project that uses it: incremental compilation keeps the old expansion in its callers.
- In a macro, splicing a tree into a quote re-owns lambdas inside it and crashes LambdaLift (`Dependencies$NoPath`); build the call with reflection (`Ref(module).select(method).appliedToArgs(...)`). `x.isInstanceOf[T]` on an abstract `quotes.reflect` type is always true; match with its extractor.
- Moving sources between modules can crash scalac only in a full compile, which incremental builds and sbt 2's disk cache hide. Verify a move from a fresh clone with an empty cache: `./sbt 'set Global / localCacheDirectory := file("<new dir>")' "<project>/compile"`. `scalafmtAll` skips `build.sbt`; also run `scalafmtSbtCheck`.
