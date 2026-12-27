---
description: Fuzz testing in UniTest with fuzz, fuzzString, and fuzzGen. Covers corpus replay, input reduction, feature guidance, slow-input limits, and longer runs.
---

# Fuzz Testing

Fuzz testing runs your code on many unexpected inputs to find one that breaks it. You
give valid samples, and UniTest edits them at random. For a first example, see the
[introduction in the Quick Start](./#_8-fuzz-testing-look-for-crashes).

Every `UniTest` has `fuzz` for bytes and `fuzzString` for UTF-8 text. A fuzz target
fails on any exception, except the ones that `withExpectedCases` accepts as
rejections of invalid input. A failed assertion in the body also fails it.

```scala
import wvlet.uni.json.JSON
import wvlet.uni.json.JSONParseException
import wvlet.uni.test.UniTest

class JSONFuzzTest extends UniTest:
  test("JSON parser rejects invalid input cleanly") {
    fuzzString("json-parse")
      .withSeeds("""{"a":[1,true,null]}""", "\"text\"")
      .withDictionary("{", "}", "[", "]", "\"", "\\u", "true", "null")
      .withCorpusDir("src/test/resources/fuzz")
      .withExpectedCases { case _: JSONParseException => } { s =>
        JSON.parseAny(s)
      }
  }
```

The target name, `json-parse` here, sets the target's corpus and crash directories. Chain
options after it, and end with the code to fuzz. A test that leaves out the code
block fails.

Each run first replays every seed and every file in `<corpusDir>/<target>/`, so a
fixed bug stays fixed. Then it mutates the inputs with bit flips, boundary integers,
inserts, deletes, splices, and dictionary tokens.

On a failure, UniTest reduces the input while it still fails with the same exception
class. It writes the result to `target/fuzz/<target>/crash-<hash>` and reports the
seed. `fuzzString` reduces text by lines and tokens, so the reduced input stays
readable:

```text
Fuzz target json-parse failed on input 20 with java.lang.ArrayIndexOutOfBoundsException: ...
  input (1 bytes, reduced from 6): 22
  as text: """
  seed=733437378479625 (replay with -- --fuzz-seed 733437378479625 --fuzz-iterations 18, or UNI_FUZZ_SEED=733437378479625 UNI_FUZZ_ITERATIONS=18)
  crash_id: java.lang.ArrayIndexOutOfBoundsException@wvlet.uni.json.JSONScanner.scanString:412
  saved to target/fuzz/json-parse/crash-af639f4c860184e5
  keep it as a regression case: mkdir -p src/test/resources/fuzz/json-parse && cp target/fuzz/json-parse/crash-af639f4c860184e5 src/test/resources/fuzz/json-parse/
```

To keep the crash as a regression case, run the printed command and fix the bug.
The replay phase checks it on every run from then on. UniTest reads corpus files
on the JVM, Scala Native, and Scala.js on Node.js. Seeds in code run on every
platform.

## Typed values with `fuzzGen`

`fuzzGen` fuzzes a target over the values of a [generator](./property), the same
`Gen` that `forAll` uses. Use it for writers and round trips, where the input is a
value instead of bytes:

```scala
import wvlet.uni.test.check.Gen
import wvlet.uni.text.csv.CSV

class CSVFuzzTest extends UniTest:
  test("written records read back the same") {
    val records = Gen.listOf(Gen.nonEmptyListOf(Gen.asciiStr).map(_.toIndexedSeq))
    fuzzGen("csv-write", records) { rs =>
      CSV.parse(CSV.writeRecords(rs)) shouldBe rs
    }
  }
```

The report shows the generated value. Reducing the input bytes also shrinks the
value, toward shorter lists and smaller numbers. UniTest skips inputs for which the
generator throws, such as a `filter` that never matches. A saved crash file replays
as long as the generator stays the same. For a type with an `Arbitrary`, pass
`Arbitrary.arbitrary[A]`.

`forAll` checks a fixed number of values. `fuzzGen` runs for a time budget and keeps
failures as corpus files.

## Shrinking trees

Byte reduction cannot remove the ancestors of a failing subtree. To shrink a tree
further, add `.withShrink(...)` with a `Shrink.tree`, which tells how to read and
replace a node's children. For the `Expr` of [Generators](./property#generators):

```scala
import wvlet.uni.test.check.Shrink

val shrinkExpr: Shrink[Expr] = Shrink.tree[Expr](
  children = {
    case Expr.Num(_)    => Nil
    case Expr.Neg(e)    => List(e)
    case Expr.Add(args) => args
  },
  withChildren = {
    case (Expr.Neg(_), Seq(e)) => Some(Expr.Neg(e))
    case (Expr.Add(_), args)   => Some(Expr.Add(args.toList))
    case _                     => None // Num has no children; Neg needs exactly one
  },
  local = {
    case Expr.Num(v) => Shrink.shrink(v).map(Expr.Num(_))
    case _           => LazyList.empty
  }
)

def eval(e: Expr): Int =
  e match
    case Expr.Num(v)    => v
    case Expr.Neg(x)    => -eval(x)
    case Expr.Add(args) => args.map(eval).sum

class ExprFuzzTest extends UniTest:
  test("negation flips the sign") {
    fuzzGen("expr-eval", expr).withShrink(shrinkExpr) { e =>
      eval(Expr.Neg(e)) shouldBe -eval(e)
    }
  }
```

The report keeps `value:`, which the saved crash file replays, and adds
`shrunk value:` with the exception it fails with.

To reduce a failing input outside a fuzz target, such as a query from a bug
report, use `wvlet.uni.test.fuzz.Reduce`. `Reduce.text`, `Reduce.lines`,
`Reduce.tokens`, `Reduce.bytes`, and `Reduce.ddmin` take a predicate that is true
while the input still fails. `Reduce.shrink` does the same for a value with a
`Shrink`.

## Feature guidance

UniTest keeps mutating inputs that show a *feature* that no earlier input showed.
Two kinds of features count:

- Each expected exception class and message. A parser that fails with
  `expected ':'` on one input and `unterminated string` on another shows that the
  second input got further.
- A label that the target passes to `fuzzFeature(label)` when it reaches a state,
  such as a branch of a parser or a recognized header:

```scala skip
fuzz("archive") { bytes =>
  if bytes.startsWith("PK".getBytes) then
    fuzzFeature("zip")
  Archive.read(bytes)
}
```

Failure reports end with `explored: N features, M inputs kept`.
`noFeatureGuidance` turns feature guidance off.

## Slow inputs

`withSlowInputMillis(ms)` fails on an input that runs longer than the limit, such
as an input that makes a parser quadratic. UniTest runs a slow input again before
it counts. An input that never finishes still blocks the test.

## Longer runs

A test run mutates 1,000 inputs per target. Set the regular budget of a target or a
suite in the test file, as in `withIterations(5000)` (see
[Settings in code](#settings-in-code)). To change a single run without editing the
file, such as for a long session or to replay a failure, add test options after `--`:

```bash
sbt "testOnly *JSONFuzzTest -- --fuzz-seconds 300"        # 5 minutes per target
sbt "testOnly *JSONFuzzTest -- --fuzz-iterations 100000"
sbt "testOnly *JSONFuzzTest -- --fuzz-seed 733437378479625 --fuzz-iterations 18"  # replay a failure
```

They work on the JVM, Scala.js, and Scala Native, and from an sbt shell that is already open. A missing or
bad value stops the run.

To change every run of a job, such as a nightly one, set environment variables before
sbt starts:

```bash
UNI_FUZZ_SECONDS=300 sbt "testOnly *FuzzTest"
```

| Test option | Environment variable | Meaning |
|------|------|------|
| `--fuzz-seconds <n>` | `UNI_FUZZ_SECONDS` | Run each target for this many seconds, with no limit on the number of inputs |
| `--fuzz-iterations <n>` | `UNI_FUZZ_ITERATIONS` | Mutate this many inputs per target, with no time limit |
| `--fuzz-seed <n>` | `UNI_FUZZ_SEED` | Start from this RNG seed |

Test options come first, then environment variables, then the settings in code. A
budget in the test options replaces both budget variables. When one source sets both
budgets, the seconds win. UniTest prints a warning for a variable with a bad value and
ignores it.

A build can set a default with `Tests.Argument`. The same option typed after `--` wins
over it:

```scala sbt
Test / testOptions += Tests.Argument("--fuzz-iterations", "5000")
```

For a test that needs an exact budget or seed, `noEnvOverrides` ignores both the test
options and the variables.

## Settings in code

| Setting | Method | Default |
|------|--------|---------|
| Mutated inputs | `withIterations(n)` | 1000 |
| Time budget | `withTimeBudgetMillis(ms)` | none |
| Input length cap | `withMaxLength(n)` | 4096 |
| Seed inputs | `withSeeds(...)` / `withSeedBytes(...)` | none |
| Dictionary | `withDictionary(...)` / `withDictionaryBytes(...)` | none |
| Corpus directory | `withCorpusDir(dir)` | none |
| Crash directory | `withCrashDir(dir)` | `target/fuzz` |
| Expected rejections | `withExpectedCases { case ... => }` | none |
| RNG seed | `withSeed(s)` | `System.nanoTime()` |
| Ignore `--fuzz-*` and `UNI_FUZZ_*` | `noEnvOverrides` | overrides on |
| Generator size (`fuzzGen`) | `withGenSize(n)` | 32 |
| Value shrinking (`fuzzGen`) | `withShrink(shrink)` / `noShrink` | none |
| Slow-input limit | `withSlowInputMillis(ms)` / `noSlowInputMillis` | none |
| Feature guidance | `withFeatureGuidance` / `noFeatureGuidance` | on |

To share settings across targets, override `fuzzConfig` on the test class. Each
target starts from it and adds its own options:

```scala
class ParserFuzzTest extends UniTest:
  override protected def fuzzConfig =
    super.fuzzConfig.withIterations(2000).withCorpusDir("src/test/resources/fuzz")
```
