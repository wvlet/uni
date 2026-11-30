---
description: Learn UniTest in one page. Set up the Scala 3 testing framework, then write assertions, fixtures, async tests, property tests, and fuzz tests, on the JVM, Scala.js, and Scala Native.
---

# UniTest Quick Start

UniTest is a testing framework for Scala 3. One dependency covers everyday
assertions, test fixtures, async tests, property-based testing, and fuzz testing,
and the same tests run on the JVM, Scala.js, and Scala Native.

```scala
import wvlet.uni.test.*

class HelloTest extends UniTest:
  test("addition works") {
    1 + 1 shouldBe 2
  }
```

- **Small to learn:** extend `UniTest`, write `test("name") { ... }`, and compare with `shouldBe`.
- **Nothing else to add:** generators, shrinking, and a fuzzer are built in.
- **Only in your tests:** add `uni-test` in the `Test` scope. Your main code does not need Uni.
- **Easy to try:** sbt runs several test frameworks in one project, so you can add UniTest suites
  next to the tests you already have.

This page sets up UniTest, lists its assertions in a [cheat sheet](#assertion-cheat-sheet),
and walks through testing one small program.

## 1. Set up

Add UniTest to an sbt project that uses Scala 3:

```scala sbt
// build.sbt
scalaVersion := "__SCALA_VERSION__"

resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
libraryDependencies += "org.wvlet.uni" %% "uni-test" % "__UNI_VERSION__" % Test
testFrameworks += new TestFramework("wvlet.uni.test.Framework")
```

For Scala.js and Scala Native on sbt 1.x, use `%%%` (see
[Installation](../guide/installation#cross-platform-projects)).

## Assertion cheat sheet

`import wvlet.uni.test.*` and extend `UniTest` to use all of these:

| Syntax | Meaning |
|:-------|:--------|
| `assert(x == y)` | Check x equals y |
| `assertEquals(a, b, delta)` | Check Float/Double equality with tolerance |
| `intercept[E] { ... }` | Catch an exception of type E |
| `x shouldBe y` | Check x == y (supports deep equality for Array, Seq) |
| `x shouldNotBe y` | Check x != y |
| `x shouldBe null` | Check x is null |
| `x shouldNotBe null` | Check x is not null |
| `x shouldBe defined` | Check x.isDefined == true (Option, Seq, String) |
| `x shouldBe empty` | Check x.isEmpty == true (Option, Seq, String) |
| `x shouldBeTheSameInstanceAs y` | Check x eq y (reference equality) |
| `x shouldNotBeTheSameInstanceAs y` | Check x ne y (reference inequality) |
| `x shouldMatch { case .. => }` | Check x matches the pattern, then run the assertions in the case |
| `x shouldContain y` | Check x contains y |
| `x shouldNotContain y` | Check x does not contain y |
| `x shouldBeInAnyOrder y` | Check the same elements in any order ([Comparing Results](./results)) |
| `fail("reason")` | Fail the test |
| `ignore("reason")` | Ignore the test |
| `cancel("reason")` | Cancel the test (e.g., setup failure) |
| `pending("reason")` | Mark test as pending |
| `pendingUntil("reason")` | Pending until condition is fixed |
| `skip("reason")` | Skip the test (e.g., platform-specific) |
| `flaky { ... }` | Report an exception thrown in the block as skipped; a failed assertion still fails |

For comparisons, use `(x > 5) shouldBe true`. Examples: [Assertions](./assertions),
[Test Control](./organizing#test-control)

## 2. The program to test

A link shortener stores URLs and gives each one a short code. It is plain Scala.
Save it as `src/main/scala/Links.scala`:

```scala
object Code:
  private val digits = ('0' to '9') ++ ('a' to 'z')

  // 35 -> "z", 36 -> "10"
  def encode(id: Int): String =
    val sb = StringBuilder()
    var n  = id
    while n > 0 do
      sb.append(digits(n % 36))
      n /= 36
    sb.reverse.toString

  def decode(code: String): Int = Integer.parseInt(code, 36)

trait LinkStore:
  def add(url: String): String
  def find(code: String): Option[String]

class InMemoryLinkStore extends LinkStore:
  private var urls = Vector.empty[String]

  def add(url: String): String =
    urls = urls :+ url
    Code.encode(urls.size)

  def find(code: String): Option[String] = urls.lift(Code.decode(code) - 1)

class LinkService(store: LinkStore):
  def shorten(url: String): String         = store.add(url)
  def resolve(code: String): Option[String] = store.find(code)
```

## 3. Write your first tests

Save this as `src/test/scala/CodeTest.scala`:

```scala
import wvlet.uni.test.*

class CodeTest extends UniTest:
  test("encode an ID") {
    Code.encode(35) shouldBe "z"
    Code.encode(36) shouldBe "10"
  }

  test("reject an invalid code") {
    val e = intercept[NumberFormatException] {
      Code.decode("?")
    }
    e.getMessage shouldContain "?"
  }

  test("find a stored link") {
    val store = InMemoryLinkStore()
    val code  = store.add("https://example.org")

    store.find(code) shouldBe defined
    store.find(code) shouldMatch { case Some(url) =>
      url shouldBe "https://example.org"
    }
    store.find("zz") shouldBe empty
  }
```

Run the tests with `sbt test`:

```text
CodeTest:
  + encode an ID (10ms)
  + reject an invalid code (0ms)
  + find a stored link (0ms)
  3 tests, 3 passed (22ms)
```

A failed assertion shows both values and the line. With `"Z"` instead of `"z"`:

```text
  - encode an ID: Expected <Z> but got <z> (CodeTest.scala:5) (10ms)
    5|     Code.encode(35) shouldBe "Z"
                                      ^
```

More: [Assertions](./assertions), [Organizing Tests](./organizing)

## 4. Share setup with fixtures

`LinkService` needs a `LinkStore`. Instead of building them in every test, say
which implementation to use, and take what you need as test arguments:

```scala
import wvlet.uni.test.*

class LinkServiceTest extends UniTest:
  addTestDesign(_.bindImpl[LinkStore, InMemoryLinkStore])

  test("resolve a shortened link") { (service: LinkService) =>
    val code = service.shorten("https://example.org")
    service.resolve(code) shouldBe Some("https://example.org")
  }

  test("start with an empty store") { (service: LinkService) =>
    service.resolve("1") shouldBe None
  }
```

UniTest builds the arguments from their constructors. `addTestDesign` gives each
test its own objects, and `addDesign` shares them across the suite. Either way,
those that are `AutoCloseable`, such as servers and temp directories, are closed for you.

More: [Fixtures & Lifecycle](./fixtures)

## 5. Test async code

Return a `Future` from the test, and UniTest waits for it:

```scala
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import wvlet.uni.test.*

class AsyncLinkTest extends UniTest:
  test("shorten in the background") {
    val service = LinkService(InMemoryLinkStore())
    Future(service.shorten("https://example.org")).map { code =>
      code shouldBe "1"
    }
  }
```

More: [Async Tests](./async), which also covers `Rx` streams

## 6. Check a property

An example checks one input. `forAll` checks a rule against 100 generated inputs,
here that decoding undoes encoding:

```scala
import wvlet.uni.test.*
import wvlet.uni.test.check.Gen

class CodePropertyTest extends UniTest:
  test("decode undoes encode") {
    forAll(Gen.posNum[Int]) { id =>
      Code.decode(Code.encode(id)) shouldBe id
    }
  }
```

When a property fails, the report has the failing input and the seed that reproduces it.

More: [Property-Based Testing](./property)

## 7. Find a bug by fuzzing

Codes come from users, so `find` must not fail on any text. `fuzzString` starts
from sample inputs and mutates them, looking for one that throws:

```scala
import wvlet.uni.test.*
import wvlet.uni.test.fuzz.FuzzConfig

class LinkFuzzTest extends UniTest:
  test("find accepts any text") {
    fuzzString("find-link", FuzzConfig().withSeeds("1", "zz")) { code =>
      InMemoryLinkStore().find(code)
    }
  }
```

This test fails, because `decode` throws on text that is not a code. UniTest
reduces the failing input to the smallest one it can find, here the empty string:

```text
  - find accepts any text: Fuzz target find-link failed on input 3 with java.lang.NumberFormatException: For input string: "" under radix 36
  input (0 bytes, reduced from 2):
  as text: ""
  seed=975750247092041 (replay with UNI_FUZZ_SEED=975750247092041)
  crash_id: java.lang.NumberFormatException@Code$.decode:13
  saved to target/fuzz/find-link/crash-cbf29ce484222325
```

The fix is in `InMemoryLinkStore`: an invalid code is not a link.

```scala skip
  def find(code: String): Option[String] =
    scala.util.Try(Code.decode(code)).toOption.flatMap(id => urls.lift(id - 1))
```

Run `sbt test` again, and every test passes.

More: [Fuzz Testing](./fuzzing)

## 8. Run what you need

```bash
sbt test                              # all tests
sbt "testOnly *CodeTest"              # one suite
sbt "testOnly * -- -t:encode"         # tests whose name contains "encode"
sbt "testOnly * -- --exclude-tags slow"
```

More: [Running Tests](./running), [Test Tags](./organizing#test-tags)

## Where to go next

| Page | What it covers |
|------|----------------|
| [Assertions](./assertions) | Examples of every check |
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

## Cross-Platform Support

| Feature | JVM | Scala.js | Scala Native |
|---------|:---:|:--------:|:------------:|
| Basic assertions | ✓ | ✓ | ✓ |
| Nested tests | ✓ | ✓ | ✓ |
| Flaky tests | ✓ | ✓ | ✓ |
| Property-based testing | ✓ | ✓ | ✓ |
| `captureLogs` from other threads | ✓ | - | ✓ |
| IDE integration | ✓ | - | - |
