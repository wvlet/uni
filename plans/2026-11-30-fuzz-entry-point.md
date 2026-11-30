# Fluent fuzz entry point

## Goals

- Write a fuzz test as a chain that ends in a code block, without importing or passing `FuzzConfig`, at call sites and in suite defaults.
- Keep options next to the target, and the target body as the visually dominant last block.

```scala
fuzz("json-parse")
  .withSeeds("""{"a":[1,true]}""")
  .withExpectedCases { case _: JSONParseException => } { bytes => parse(bytes) }
```

## Background

- Today the config is a second argument: `fuzz("t", FuzzConfig().withSeeds(...)) { ... }`. A target that sets options imports `FuzzConfig` and nests a chain inside an argument list.
- The target name is required: it names the corpus directory replayed on every run and the crash directory. Existing corpus files are stored under these names.
- Suites share defaults by overriding `fuzzConfig`.
- Passing a fresh `FuzzConfig()` today drops the suite defaults. A chain starts from them.
- The current API has shipped in releases. Breaking changes without aliases are the project's stated preference at this stage.

## Design

Lane: Standard — changes a public testing API.

- User flow: call `fuzz("target")` inside a test, chain any `withXXX` / `noXXX`, and end with `{ input => ... }`. With no options, `fuzz("target") { bytes => ... }` is unchanged. Failures, replay, and crash files behave as today.
- `fuzz`, `fuzzString`, and `fuzzGen(target, gen)` each return an immutable `Fuzz[A]` whose chain starts from the suite's `fuzzConfig`. `Fuzz[A]` has the options of `FuzzConfig` and runs when applied to a body.
- `fuzzGen`'s `shrink` argument becomes `.withShrink(shrink)` / `.noShrink` (off by default), on a typed-target subclass whose options keep that type, so they chain in any order. Text and byte targets keep their own reducers.
- Suite defaults extend `super.fuzzConfig`, as in `override protected def fuzzConfig = super.fuzzConfig.withIterations(2000)`, which needs no import. `FuzzConfig` stays as the settings type behind it.
- The `config` parameter is removed from the three methods (breaking, no alias). All callers, docs, the agent page, and the `uni` skill move to the chain.
- A chain without a block compiles silently, so a `fuzz(...)` created in a test that never runs fails that test, naming the target. All copies in a chain share one "ran" marker. The check runs in the test body wrapper shared by both test runners, only when the body completes normally, so skipped, pending, and failed results are unchanged.
- Tests cover each input kind, inherited defaults, `withShrink`, and the forgotten block.
- The ADR gets an update, since it records the config and `shrink` parameters. The `uni` plugin version is bumped, and its snippets compile and validate.

## Alternatives and Why Not?

- **Options first: `fuzz.withSeeds(...)("name") { ... }`.** Closest to the literal request, and can see suite defaults. But the name that identifies the corpus and crash files ends up after the options, next to the body.
- **`Fuzz.withXXX` as a suite member.** Same trade-off as above; the capital letter differs from `forAll` and `test`.
- **No name: `fuzz.withSeeds(...) { ... }`, named after the test.** Shortest, but renaming a test would silently detach its corpus, and two targets in one test would collide.
- **`.withConfig(config)` or keeping the config argument.** Two ways to write the same test, and both drop suite defaults.
