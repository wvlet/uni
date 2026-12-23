# Lean specs for Uni

This Lake project states parts of Uni's semantics in [Lean 4](https://lean-lang.org/), proves their
properties, and generates test cases that Uni's own UniTest suites replay. Lean is a spec and a test
oracle here, never a dependency: no published artifact and no sbt project uses it.

| Model | Covers | Generated cases | Replayed by |
| --- | --- | --- | --- |
| `UniSpec/Rx.lean` | `map`, `filter`, `take` completion rules, and `changes` | `uni/src/test/scala/wvlet/uni/rx/RxSpecCases.scala` | `RxSpecTest` (JVM, JS, Native) |
| `UniSpec/RxNested.lean` | `concat`, `merge`, `flatMap` completion rules | `uni/src/test/scala/wvlet/uni/rx/RxNestedSpecCases.scala` | `RxNestedSpecTest` (JVM, JS, Native) |
| `UniSpec/RxRecover.lean` | `recover` and the old default and continuous modes, kept as the baseline `RxR3.lean` compares against | none (the R3 cases replace them) | none |
| `UniSpec/RxLive.lean`, `UniSpec/RxLiveFanIn.lean` | `flatMap`/`transformRx` switching, `recoverWith`, `split`, `zip`/`join`, `merge`, `parFlatMap` permits, `take`, and cancel over live `RxVar`s, under `RxRunner`'s single semantics | `uni/src/test/scala/wvlet/uni/rx/RxLiveSpecCases.scala` | `RxLiveSpecTest` (JVM, JS, Native) |
| `UniSpec/RxR3.lean`, `UniSpec/RxR3Ops.lean` | The target event model (`OnError` never ends a stream, `OnCompletion` with a result does), proofs that the old default and continuous modes are projections of it, and `flatMap`, `take`, `recoverWith` under it (see `plans/2026-11-21-rx-r3-event-model.md`) | `uni/src/test/scala/wvlet/uni/rx/RxR3SpecCases.scala` (`map`, `filter`, `take`, `recover`, `flatMap`, `recoverWith`) | `RxR3SpecTest` (JVM, JS, Native), through `run` and `runContinuously` |
| `UniSpec/RxPause.lean` | The order in which the paused sources of a `flatMap` go on, with a proof that pausing never changes the output | `uni/src/test/scala/wvlet/uni/rx/RxPauseSpecCases.scala` | `RxPauseSpecTest` (JVM, JS, Native) |
| `UniSpec/MsgPack.lean` | MessagePack integer, str/bin/array/map/ext header, float, and timestamp bytes | `uni/src/test/scala/wvlet/uni/msgpack/spi/MsgPackSpecCases.scala` | `MsgPackSpecTest` (JVM, JS, Native) |
| `UniSpec/HttpReader.lean`, `UniSpec/HttpSmuggle.lean`, `UniSpec/HttpSmuggleProof.lean`, `UniSpec/HttpReaderExtend.lean`, `UniSpec/HttpReaderLimits.lean` | HTTP/1.1 request framing on a keep-alive connection (the built-in JVM and Native servers); agreement with a family of lenient parsers on every request it keeps the connection open after (no request smuggling, proven as `no_smuggling`); a proof that bytes after a decided outcome never change it; and the size limits, with a bound on the bytes a head needs | `uni/.jvm-native/src/test/scala/wvlet/uni/http/HttpReaderSpecCases.scala` | `HttpReaderSpecTest` (JVM, Native) |
| `UniSpec/DecodeBounds.lean` | The decoders' input-range check and declared-size bound under 32- and 64-bit wraparound: the range check accepts exactly the ranges inside the array, while the naive `offset + length <= size` does not | `uni/src/test/scala/wvlet/uni/io/codec/DecodeBoundsSpecCases.scala` | `DecodeBoundsSpecTest` (JVM, JS, Native) |
| `UniSpec/DomRender.lean` | Where `DomRenderer` places `Rx` sections, keyed lists (`each`), and `RxElement`s, and which nodes it keeps | `uni-dom-test/src/test/scala/wvlet/uni/dom/DomRenderSpecCases.scala` | `DomRenderSpecTest` (Chromium) |

You need Lean only to change a model. `./sbt test` runs the checked-in cases without it.

## Build and regenerate

Install [elan](https://github.com/leanprover/elan) (for example `brew install elan-init`), which
picks the Lean version in `lean-toolchain`. A weekly workflow
([`lean-update.yml`](../../.github/workflows/lean-update.yml)) bumps that file to the newest stable
Lean release in a `deps/lean-toolchain` PR, which merges once the required `Lean spec` check passes. Then, in this directory:

```bash
lake build --wfail      # check every proof, run the proof gate, and build the generators
lake exe gen-rx-cases        # rewrite RxSpecCases.scala from the Rx model
lake exe gen-rx-nested-cases # rewrite RxNestedSpecCases.scala from the nested-stream Rx model
lake exe gen-rx-r3-cases     # rewrite RxR3SpecCases.scala from the R3 event model
lake exe gen-msgpack-cases   # rewrite MsgPackSpecCases.scala from the MessagePack model
lake exe gen-http-reader-cases # rewrite HttpReaderSpecCases.scala from the request-framing model; fails if a lenient parser frames a request differently
lake exe gen-rx-live-cases   # rewrite RxLiveSpecCases.scala from the live-RxVar models
lake exe gen-dom-render-cases  # rewrite DomRenderSpecCases.scala; fails if the model's renderer disagrees with its spec
lake exe gen-rx-pause-cases  # rewrite RxPauseSpecCases.scala from the pause model
lake exe gen-decode-bounds-cases # rewrite DecodeBoundsSpecCases.scala from the decoder bounds model
```

Commit the regenerated Scala file with the model change. The `Lean spec` CI job fails when the
checked-in cases differ from the model's output.

## Planted bugs

The HTTP reader cases are only as good as the bugs they catch.
[`mutants/mutate_http_reader.py`](mutants/mutate_http_reader.py) plants bugs that lenient HTTP
parsers have shipped (a bare LF, whitespace before the colon, the last `Content-Length` winning, an
off-by-one at each size limit, and others) in `SocketHttpProtocol.scala`, one at a time. For each one
it runs `HttpReaderSpecTest` and restores the file. From the repository root:

```bash
python3 spec/lean/mutants/mutate_http_reader.py            # every mutant, a few minutes
python3 spec/lean/mutants/mutate_http_reader.py two-hosts  # just the named ones
```

A mutant that survives means a missing case: add an input to `GenHttpReaderCases.lean` and
regenerate. Run it when the model or the reader changes. It is not part of CI, because each
mutant recompiles `uni`.

With `--fuzz`, each mutant runs `HttpReaderFuzzTest` instead (with a fixed `UNI_FUZZ_SEED`), which
scores what fuzzing finds on its own. That target checks every mutated input against the lenient
parsers of `HttpSmuggle.lean` (ported to `HttpSmuggleModel.scala`), three RFC 9112 rules on
accepted requests, and the outcomes of the model itself, through the fuzz oracle below. The script
builds the oracle first, so `--fuzz` needs Lean. It kills all 18 mutants; without the oracle it
killed 8.

```bash
python3 spec/lean/mutants/mutate_http_reader.py --fuzz
```

## Fuzz oracle

`lake exe http-reader-oracle <maxLine> <maxHeader> <maxBody>` runs `readAll` from
`UniSpec/HttpReader.lean` as a long-lived process: it reads one hex-encoded input per stdin line
and prints that input's outcomes on one line, each one's `Outcome.text` hex-encoded, separated by
spaces. `HttpReaderFuzzTest` starts it once per run (JVM only) and fails on any input where
`HttpConnectionReader` gives other outcomes, so fuzzing checks the reader against the model on
inputs no generated case holds. The test finds the executable at Lake's default output
(`spec/lean/.lake/build/bin/http-reader-oracle`, after `lake build`) or at the path in
`UNI_LEAN_HTTP_ORACLE`. Without either it logs that it skips the model check, so `./sbt test`
still needs no Lean; a path set in `UNI_LEAN_HTTP_ORACLE` must exist. The nightly
[`fuzz.yml`](../../.github/workflows/fuzz.yml) job builds the oracle and sets the variable.
`LeanOracle` (in the same test directory) is the process bridge, which another model's oracle can
reuse.

## Changing a model

- When `RxRunner` or `OffsetPacker` behaviour changes on purpose, change the model first, re-prove
  the theorems, and regenerate. A failing spec test then shows where the Scala code disagrees with
  the new rule.
- When a theorem no longer holds, the rule it states changed: update the docs page that states it as well.
- Write encoders as if-chains with one proof step per branch: a `first | ...` that tries the wrong
  lemma can hit maximum recursion unfolding `be k n`, which `first` doesn't catch.
- Refactor overlapping list-literal matches (`'\r' :: '\n' :: r | _ :: _ :: _ | _`) into an `if`-based helper, as `crlf` in `HttpReader.lean` is, so one lemma covers it.
- `simp` rewrites `decide (x ≠ c)` into `!decide (x = c)`, after which hypotheses stop matching; use `unfold`, `rw`, or `exact` near such predicates.
- Pass fuel arguments explicitly in recursive lemmas: `_` isn't inferred before `simp`'s side goals run.
- `lake build --wfail` fails on unused `simp` arguments and deprecated names.
- The Rx models leave out concurrency. Only the live-var models (`RxLive.lean`,
  `RxLiveFanIn.lean`) model cancellation. `RxRunner` has one semantics: the R3 cases check it
  through `runContinuously` and through `run`, whose sink ends at the first error or end. The
  nested-stream cases are synchronous only. `RxRecover.lean` and the default mode of `RxNested.lean`
  and `Rx.lean` describe `run`'s view (a stream cut at its first error or end). The
  MessagePack model leaves out payload bytes and `unpackValue` dispatch. The
  DOM model leaves out attributes, bindings, events, portals, `onMount` timing, and re-entrant
  updates (a render that sets a variable). Add a theorem only for behaviour a model can express.
