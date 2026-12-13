---
description: "Structure UniTest suites: nested tests, skip, pending, flaky, and cancelled tests, platform detection, and test tags selected from sbt."
---

# Organizing Tests

## Basic test structure

```scala
import wvlet.uni.test.UniTest

class CalculatorTest extends UniTest:
  test("add two numbers") {
    val result = 2 + 3
    result shouldBe 5
  }

  test("subtract two numbers") {
    val result = 5 - 3
    result shouldBe 2
  }
```

## Nested tests

Define a test inside another test to group related checks:

```scala
class MathTest extends UniTest:
  test("arithmetic operations") {
    val x = 10

    test("addition") {
      (x + 5) shouldBe 15
    }

    test("multiplication") {
      (x * 2) shouldBe 20
    }
  }
```

Nested test names include their parent context: `"arithmetic operations / addition"`.

## Test control

All of these are in the [Assertion Cheat Sheet](./#assertion-cheat-sheet).

### Skip tests

```scala test
test("platform-specific test") {
  if isScalaJS then
    skip("Not supported on Scala.js")

  // JVM-only code, e.g., accessing a system property
  System.getProperty("java.version") shouldNotBe null
}
```

### Pending tests

```scala test
test("future feature") {
  pending("Implementation not complete yet")
}

test("blocked by issue") {
  pendingUntil("Issue #123 is fixed")
}
```

### Flaky tests

Tag a test with `Flaky`, or wrap code in `flaky`, to report its failures as skipped:

```scala test
test("network test", Flaky) {
  // Failures become skipped instead of failed
  fetchFromNetwork() shouldBe "expected"
}

// Or wrap specific code
test("partially flaky") {
  val stableResult = computeLocally()
  stableResult shouldBe 42

  flaky {
    val unstableResult = fetchFromNetwork()
    unstableResult shouldBe "expected"
  }
}
```

### Cancel and ignore

```scala test
test("requires setup") {
  if !setupComplete then
    cancel("Setup failed, cannot run test")

  runTest()
}

test("deprecated test") {
  ignore("This test is no longer relevant")
}
```

### Platform detection

```scala test
test("platform-specific behavior") {
  if isScalaJVM then
    // JVM-specific assertions
    System.getProperty("os.name") shouldBe defined

  if isScalaJS then
    // Scala.js-specific assertions
    skip("JVM-only test")

  if isScalaNative then
    // Scala Native-specific assertions
    skip("JVM-only test")
}
```

## Test tags

Pass one or more tags after the test name to group tests, then run or skip a
group from sbt. One suite can hold unit, integration, and UI tests and still run
one kind at a time.

```scala test
test("renders the toolbar", UI) {
  // ...
}

test("hits the real database", Integration, Slow) {
  // ...
}

test("end-to-end happy path", Smoke) {
  // ...
}

test("retried under load", Flaky) {
  // ...
}
```

Built-in tags are in scope in any `UniTest`:

| Tag | Name | Meaning |
|-----|------|---------|
| `Integration` | `integration` | Uses real external systems |
| `Smoke` | `smoke` | Quick sanity check, run as a fast pre-merge subset |
| `Slow` | `slow` | Usually excluded from the inner-loop run |
| `Flaky` | `flaky` | A failure is reported as skipped instead of failing the build |
| `UI` | `ui` | UI-layer test |
| `Electron` | `electron` | Electron-layer test, for desktop apps built on Uni's Electron support |

Define your own tags with `TestTag("name")`, or as an object when you reuse
one across suites:

```scala test
import wvlet.uni.test.TestTag

case object Gpu extends TestTag("gpu")

test("trains on the GPU", Gpu, Slow) {
  // ...
}

test("legacy path", TestTag("legacy")) {
  // ...
}
```

A bare string also works, as in `test("x", "legacy")`, with
`import scala.language.implicitConversions` at the call site.

### Selecting tests by tag

Pass `--tags` and `--exclude-tags` after `--`. Both refer to a tag's name:

```bash
sbt "testOnly * -- --tags ui"                  # only tests tagged ui
sbt "testOnly * -- --tags ui --tags slow"      # tests tagged both ui and slow
sbt "testOnly * -- --exclude-tags slow"        # everything except slow tests
sbt "testOnly * -- --exclude-tags flaky"       # skip known-flaky tests
```

- With repeated `--tags`, a test must have every listed tag.
- `--exclude-tags` drops tests that have any listed tag, and wins over `--tags`.
- With no `--tags`, every test is included.
- Tags apply to top-level tests. Nested tests run with their parent.

## Best practices

- Avoid mocks. Use real implementations or in-memory versions.
- Bind test objects with `addDesign` or `addTestDesign`, and take them as test arguments. Share setup through fixture traits that extend `UniTest`. See [Reusable Fixtures](./fixtures#reusable-fixtures).
- Check types with `shouldMatch` instead of `asInstanceOf`.
- Test one behavior per test, and name the test after that behavior.
- Write comparisons as Boolean expressions: `(x > 5) shouldBe true`.
- Wrap code that fails on purpose in `captureLogs` and check the warning, instead of lowering log levels. See [Testing Error Paths](./logs).
