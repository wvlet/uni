---
description: UniTest is a testing framework for Scala 3 on the JVM, Scala.js, and Scala Native, with assertions, Design fixtures, property-based testing, and fuzzing.
---

# UniTest

UniTest is a lightweight testing framework for Scala 3. It provides a simple, expressive API for writing tests with minimal boilerplate while supporting cross-platform development (JVM, Scala.js, Scala Native).

## Quick Start

Add the dependency to your build:

```scala sbt
libraryDependencies += "org.wvlet.uni" %% "uni-test" % "__UNI_VERSION__" % Test
testFrameworks += new TestFramework("wvlet.uni.test.Framework")
```

Write your first test:

```scala
import wvlet.uni.test.UniTest

class MyTest extends UniTest:
  test("addition works") {
    (1 + 1) shouldBe 2
  }
```

Run tests:

```bash
sbt test
```

## Guide

| Page | What it covers |
|------|----------------|
| [Assertions](./assertions) | `shouldBe`, `shouldContain`, `shouldMatch`, `intercept`, and the other checks |
| [Organizing Tests](./organizing) | Nested tests, skip/pending/flaky, platform detection, and tags |
| [Fixtures & Lifecycle](./fixtures) | Test arguments from a Design, hooks, and reusable fixtures |
| [Async Tests](./async) | `Future` and `Rx` test bodies, and subscription leaks |
| [Testing Error Paths](./logs) | `captureLogs`, `captureStdout`, and `captureStderr` |
| [Comparing Results](./results) | Rows in any order, NULL equality, and float tolerance |
| [Property-Based Testing](./property) | `forAll`, generators, and shrinking |
| [Fuzz Testing](./fuzzing) | `fuzz`, `fuzzString`, and `fuzzGen`, with corpus replay and reduction |
| [Running Tests](./running) | sbt commands, test output, and log capture |

To test Scala.js UI components in a real browser, see [DOM Testing](../dom/testing)
and the [sbt-uni-playwright Plugin](../build/sbt-uni-playwright).

## Best Practices

1. **Avoid mocks** - Use real implementations or in-memory versions
2. **Use Design for wiring** - Bind test objects with `addDesign` / `addTestDesign` and take them as test arguments; share setup through fixture traits that extend `UniTest`. See [Reusable Fixtures](./fixtures#reusable-fixtures)
3. **Prefer `shouldMatch`** - Use pattern matching for type checks instead of `asInstanceOf`
4. **One behavior per test** - Keep tests focused on a single behavior
5. **Descriptive names** - Test names should describe the expected behavior
6. **Use boolean expressions** - For comparisons: `(x > 5) shouldBe true`
7. **Capture expected errors** - Wrap code that fails on purpose in `captureLogs` and assert on the warning, instead of lowering log levels. See [Testing Error Paths](./logs)

## Cross-Platform Support

UniTest works across all Scala 3 platforms:

| Feature | JVM | Scala.js | Scala Native |
|---------|:---:|:--------:|:------------:|
| Basic assertions | ✓ | ✓ | ✓ |
| Nested tests | ✓ | ✓ | ✓ |
| Flaky tests | ✓ | ✓ | ✓ |
| Property-based testing | ✓ | ✓ | ✓ |
| `captureLogs` from other threads | ✓ | - | ✓ |
| IDE integration | ✓ | - | - |

## Package

```scala
import wvlet.uni.test.UniTest
// Property-based testing is part of UniTest — nothing else to import.
// For custom generators / shrinkers:
import wvlet.uni.test.check.{Arbitrary, Gen, Shrink, PropertyConfig}
```
