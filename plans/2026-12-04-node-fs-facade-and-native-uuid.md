# Node fs facade and random UUIDs on Scala Native

Follow-up to `plans/2026-12-04-durable-file-primitives.md` (worktree `swift-juggling-noether`, branch `feature/durable-file-primitives`). That PR adds `WriteOptions(mode, sync)`, `moveIfAbsent`, `atomicReplace`, `syncDirectory`, uni exceptions that extend `IOException`, and Node fs error mapping. This note adds none of those.

## Goals

- Settle item 7: should uni ship a public Node `fs` facade for downstream Scala.js code?
- Settle item 8: how shared JVM/JS/Native code gets a random (v4) `java.util.UUID` on Scala Native, where `UUID.randomUUID` does not link today.
- Outcome: wvlet's L-Store (and similar code) needs no hand-written Node `fs` facade and no hand-rolled UUID code.

## Background

- **Item 7**
  - `NodeFSModule` in `uni-core/.js/.../io/NodeFS.scala` is `private[io]`. wvlet's `NodeLocalLogStorage` has its own `@JSImport("fs")` facade for `openSync('wx')`, `writeSync`, `fsyncSync`, `linkSync`, `renameSync`, and `openSync(dir, 'r')` + fsync.
  - After the durable-primitives PR, each of these has a FileSystem method: synced write (`WriteOptions.withSync`), exclusive publish (`moveIfAbsent`), replace (`atomicReplace`), and folder fsync (`syncDirectory`). wvlet can then merge its two LocalLogStorage implementations into one shared one.
  - A public facade would be a large, Node-version-bound API surface: typings, overloads, and option objects that uni would have to keep stable.
- **Item 8**
  - Scala Native javalib 0.5.13 defines `java.util.UUID.randomUUID` as `new java.security.SecureRandom()` + `nextBytes`. It does **not** ship `java.security.SecureRandom`; the `java/security` package has only exception classes and `Principal`. The 0.5.13 snapshot from 2026-11-14 is the same. So any call to `randomUUID` fails at link time on Native.
  - This matches Scala.js, where `scala-js-java-securerandom` supplies the class. Scala Native expects a library to supply it the same way.
  - uni already has a cross-platform CSPRNG: `wvlet.uni.util.SecureRandom.getInstance`. On Native it uses `NativeSecureRandom` (getentropy / BCryptGenRandom), on JVM `SecureRandom.getInstanceStrong`, on JS `java.security.SecureRandom`.
  - Code works around the gap today with non-crypto `scala.util.Random`: uni's `IcebergWrite.newUuid` / `newId` (comment: "Scala Native has no SecureRandom"), uni's `AwsSso` token-cache temp-file suffix (comment: "Not UUID: Scala Native has no SecureRandom"), and wvlet's engine `uuid()` function. wvlet's `LocalLogStorageCompat` calls `UUID.randomUUID` from `.jvm` code only.
  - `design/platforms.md` records the trap today: "javalib has no `SecureRandom` ... Use `scala.util.Random` for names that need not be cryptographic."
  - On JVM, uni's `SecureRandom.getInstance` is one process-wide `getInstanceStrong`, which can block on Linux (NativePRNGBlocking). The JDK's `UUID.randomUUID` uses the non-blocking default `SecureRandom`.
  - Defining `java.security.SecureRandom` in uni-core's `.native` folder would make `randomUUID` link for every downstream Native app. But it is a link-time override: when javalib later ships the class, or another library ships its own shim, two jars define one class. Which one wins then depends on classpath order or fails the link, and the user cannot tell from their code. It also makes uni-core a provider of a JDK API surface (`getInstance`, `getInstanceStrong`, `generateSeed`, `getAlgorithm`, ...) that callers will expect to behave like the JDK's.

## Design

Lane: **Standard**. Item 8 adds public API, and the shim alternative would change what every downstream Native binary links.

- **Item 7: no public Node fs facade.** `NodeFSModule` stays `private[io]`. `docs/core/filesystem.md` gets a short note: on Node, use FileSystem's durable primitives instead of calling `fs` directly, and here is which method replaces which `fs` call (`openSync('wx')` → `WriteMode.CreateNew`, `writeSync` + `fsyncSync` → a synced write, `linkSync` → `moveIfAbsent`, `renameSync` → `atomicReplace`, `openSync(dir)` + fsync → `syncDirectory`). The user chose to put it in the durable-primitives PR, but that PR (#1286) merged first, so the note ships in this PR.
- **Item 8: a uni random-UUID helper, no `java.*` shim.**
  - Add a cross-platform `UUIDv4.newUUID(): java.util.UUID` in `wvlet.uni.util`, next to `UUIDv7`. A `String` form is just `.toString`.
  - Randomness per platform: JVM and JS delegate to `UUID.randomUUID()` (JDK default `SecureRandom` on JVM, so no blocking; JS already links `scalajs-java-securerandom`). Native fills 16 bytes from `NativeSecureRandom` and sets the version and variant bits.
  - Replace the workarounds in uni (`IcebergWrite.newUuid` / `newId`, the `AwsSso` temp-file suffix), so they use a CSPRNG.
  - Update the `design/platforms.md` rule: shared code uses `UUIDv4.newUUID()` instead of `UUID.randomUUID()`, not `scala.util.Random`.
  - Docs: `docs/core/utilities.md` lists `UUIDv4` next to `UUIDv7`, `ULID`, and `NanoId`, with one line on when to use which (v7 for sortable keys, v4 for plain random IDs). It also notes that `java.util.UUID.randomUUID` does not link on Scala Native, so shared code should call `UUIDv4.newUUID()`.
  - Tests (shared, all three platforms): version 4 and IETF variant bits, round-trip through `UUID.fromString`, and no duplicates in a batch.
- **Follow-up in wvlet (out of scope):** after a uni release, the engine's `uuid()` and L-Store switch to `UUIDv4.newUUID()`.

Questions for the card:
- Item 7: confirm "no public facade, document the FileSystem primitives instead".
- Item 8: confirm the `UUIDv4` helper instead of a `java.security.SecureRandom` shim. Name: `UUIDv4.newUUID()` (mirrors `UUIDv7.newUUIDv7()`, returns `java.util.UUID`), or something else.
- Timing: the item 7 docs note depends on the durable-primitives PR. Options: (a) this PR ships only item 8 now, and the item 7 note goes into the durable-primitives PR's already-planned docs section (I would message that session; it changes its PR); (b) this PR waits and rebases onto main after that PR merges. Recommend (a).

## Alternatives and Why Not?

- **Public Node fs facade** — duplicates FileSystem, ties uni to Node typings, and the one user (L-Store) no longer needs it. A downstream project that needs other `fs` calls (watch, streams) can write a small `@JSImport` of its own.
- **`java.security.SecureRandom` shim in uni-core `.native`** — fixes third-party `randomUUID` calls for free, but it is a silent link-time override with a duplicate-class risk when javalib or another library adds the class, and uni would carry a JDK-compatible API. Worth reconsidering only if a dependency we cannot change calls `randomUUID` on Native.
- **Shim in a separate opt-in artifact** (like `scala-js-java-securerandom`) — keeps the override explicit, but adds a module and a release artifact for a case no current user has.
- **Only document `UUIDv7`** — v7 leaks creation time and is ordered; callers that want opaque random IDs (Iceberg, SQL `uuid()`) would keep hand-rolling v4 with weak randomness.
- **Contribute `SecureRandom` to Scala Native javalib upstream** — the right long-term fix and complementary to this; the helper still works after it lands.
