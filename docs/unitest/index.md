---
description: Learn UniTest in one page. Set up the Scala 3 testing framework, then write assertions, fixtures, async tests, property tests, and fuzz tests, on the JVM, Scala.js, and Scala Native.
---

# UniTest quick start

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

- Extend `UniTest`, write `test("name") { ... }`, and compare with `shouldBe`.
- Generators, shrinking, and a fuzzer are built in.
- Add `uni-test` in the `Test` scope. Your main code does not need Uni.
- sbt runs several test frameworks in one project, so UniTest suites can sit next to your
  existing tests.

This page sets up UniTest, lists [assertions](#assertion-cheat-sheet) and
[sbt commands](#sbt-cheat-sheet), and tests one small program step by step.

## 1. Set up

Add UniTest to an sbt project that uses Scala 3 and JDK 24 or later (prefer the
[latest LTS release](../guide/principles#latest-lts-jdk), JDK 25):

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
| `flaky { ... }` | Report a failure in the block as skipped |

For comparisons, use `(x > 5) shouldBe true`. Examples: [Assertions](./assertions),
[Test Control](./organizing#test-control)

## sbt cheat sheet

Run these from your shell, or start `sbt` once and type the part in quotes at its prompt:

| Command | What it runs |
|:--------|:-------------|
| `sbt test` | All tests (on sbt 2, only those affected by changes) |
| `sbt testFull` | All tests again, changed or not (sbt 2) |
| `sbt "testOnly *CodeTest"` | Suites whose full name ends with `CodeTest` |
| `sbt "testOnly * -- encode"` | Top-level tests whose name contains `encode` |
| `sbt "testOnly * -- outer/inner"` | Nested tests matching `inner`, inside tests matching `outer` |
| `sbt "testOnly *CodeTest -- -l debug"` | One suite, showing debug logs |
| `sbt "testOnly * -- --tags slow"` | Tests tagged `slow` |
| `sbt "~testOnly *CodeTest"` | One suite, again after every source change |

UniTest options go after `--` and can be combined, as in
`testOnly *CodeTest -- encode -l debug`. For all options, see [Running Tests](./running).

## 2. The program to test

A link shortener stores URLs and gives each one a short code. Save it as `src/main/scala/Links.scala`:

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

`LinkService` needs a `LinkStore`. Bind the implementation once, and take what a test needs
as test arguments:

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
test its own objects, so one test cannot affect another. [Step 5](#_5-open-and-close-resources)
shows how to share objects across tests and close them.

More: [Fixtures & Lifecycle](./fixtures)

## 5. Open and close resources

For a database, a server, or a temp directory, write a class that extends
`AutoCloseable`. Acquire the resource in the constructor and release it in `close()`.
Bind the class in the suite's **Design**, which describes how to build the objects your
tests need, and take it as a test argument:

```scala
import wvlet.uni.log.LogSupport
import wvlet.uni.test.*

// Slow to start, so the whole suite shares one
class TestDatabase extends LogSupport with AutoCloseable:
  info("start database")
  override def close(): Unit = info("stop database")

// Cheap to open, so each test gets its own
class Connection(db: TestDatabase) extends LogSupport with AutoCloseable:
  info("open connection")
  def query(sql: String): Int = 1
  override def close(): Unit = info("close connection")

class DatabaseTest extends UniTest:
  addDesign(_.bindSingleton[TestDatabase])   // shared by the tests of this suite
  addTestDesign(_.bindSingleton[Connection]) // new for each test

  test("query") { (conn: Connection) =>
    conn.query("select 1") shouldBe 1
  }

  test("another query") { (conn: Connection) =>
    conn.query("select 2") shouldBe 1
  }
```

UniTest passes the shared `TestDatabase` to each `Connection`. The log output, with
timestamps removed, shows when each resource opens and closes:

```text
info [TestDatabase] start database    - (DatabaseTest.scala:6)
info [Connection]   open connection   - (DatabaseTest.scala:11)
info [Connection]   close connection  - (DatabaseTest.scala:13)
info [Connection]   open connection   - (DatabaseTest.scala:11)
info [Connection]   close connection  - (DatabaseTest.scala:13)
info [TestDatabase] stop database     - (DatabaseTest.scala:7)
```

| Bind with | Created | Closed | Use for |
|-----------|---------|--------|---------|
| `addDesign` | Once, when a test first needs it | After the last test of the suite | Slow resources: servers, databases |
| `addTestDesign` | For each test that needs it | After that test | Cheap or changeable state: connections, temp directories |

Resources close when a test fails, too, in reverse order of creation. A resource that no
test asks for is never opened. For a class that is not `AutoCloseable`, bind its release
with `onShutdown`:

```scala
class EmbeddedServer extends LogSupport:
  def stop(): Unit = info("stop server")

class ServerTest extends UniTest:
  addDesign(_.bindSingleton[EmbeddedServer].onShutdown(_.stop()))

  test("use the server") { (server: EmbeddedServer) =>
    server shouldNotBe null
  }
```

To share resources across suites, see [Reusable Fixtures](./fixtures#reusable-fixtures).

## 6. Test async code

Uni represents work that finishes later, such as an HTTP request, as an **`Rx`**. Put
the assertions in `map`, and **make the `Rx` the last expression of the test**. UniTest
subscribes to it, waits for its first value, and reports the result.

This step tests Uni's HTTP client, so add `uni` as a test dependency:

```scala sbt
libraryDependencies += "org.wvlet.uni" %% "uni" % "__UNI_VERSION__" % Test
```

The test starts its own server on a free port, as a resource like the database in step 5,
and builds the client from it:

```scala
import wvlet.uni.http.{Http, HttpAsyncClient, Request, Response}
import wvlet.uni.log.LogSupport
import wvlet.uni.test.*

class TestServer extends LogSupport with AutoCloseable:
  private val server = Http
    .server
    .withPort(0) // use any free port
    .withHandler { request =>
      if request.path.startsWith("/hello/") then
        Response.ok(s"Hello, ${request.path.stripPrefix("/hello/")}!")
      else
        Response.notFound
    }
    .start()

  def uri: String = s"http://localhost:${server.localPort}"

  override def close(): Unit =
    server.close()
    info("stop server")

class HttpClientTest extends UniTest:
  addDesign(
    _.bindSingleton[TestServer]
      .bindProvider[TestServer, HttpAsyncClient](server =>
        Http.client.withBaseUri(server.uri).newAsyncClient
      )
  )

  test("send a request") { (client: HttpAsyncClient) =>
    client.send(Request.get("/hello/Ann")).map { response =>
      response.contentAsString shouldBe Some("Hello, Ann!")
    }
  }
```

The test fails if an assertion fails or if the `Rx` fails. The client and the server stay
open until the `Rx` ends. This example runs on the JVM and Scala Native. On Node.js, wait for
the server's `whenReady` before you use the port.

An `Rx` that is not the last expression never runs, so its assertions are not checked. A test
can return a Scala `Future` in the same way.

For more, see [Async Tests](./async), and [Rx Basics](../rx/basics) if `Rx` is new to you.

## 7. Property-based testing: check a rule

The tests so far are *example-based*: you choose an input and the expected answer. In a
*property-based* test, you write a rule that holds for every input, called a **property**,
and UniTest generates the inputs. This function has a bug:

```scala
import wvlet.uni.test.*

// Returns the largest number in a list. BUG: wrong for negative numbers (fixed below)
def largest(numbers: List[Int]): Int =
  var result = 0
  for n <- numbers do
    if n > result then
      result = n
  result

class LargestTest extends UniTest:
  // You choose the input and write the expected answer
  test("an example") {
    largest(List(3, 9, 4)) shouldBe 9
  }

  // UniTest chooses the inputs, and you write a rule that always holds
  test("the largest number is in the list") {
    forAll { (numbers: List[Int]) =>
      if numbers.nonEmpty then
        numbers shouldContain largest(numbers)
    }
  }
```

`forAll` runs its body with 100 random lists. The example passes, but the property
fails (lines wrapped here):

```text
  + an example
  - the largest number is in the list:
      Expected <List(-1760582716)> to contain <0>
      (property input: List(-1), seed=976925048672291)
```

UniTest then **shrinks** the failing input and reports the simplest one that still fails
as `property input`. `List(-1)` points at the bug: `result` starts at 0, so a list of
negative numbers returns 0. Start from the first number instead, and the test passes:

```scala skip
  var result = numbers.head
```

A property needs no expected answer. These rules fit many functions:

| Rule | Example |
|------|---------|
| Undoing gives back the original | `decode(encode(x)) shouldBe x` |
| The result is always valid | a sorted list is in order, a price is never negative |
| Doing it twice changes nothing more | `normalize(normalize(s)) shouldBe normalize(s)` |
| A simpler way agrees | `fastSum(xs) shouldBe xs.sum` |

For generators and configuration, see [Property-Based Testing](./property).

## 8. Fuzz testing: look for crashes

**Fuzz testing** checks code that reads outside input, such as user text, files, or
network messages. You give a valid sample, called a **seed**. UniTest edits it at random
and runs your code on each result. The test fails when the code throws an exception or an
assertion fails.

This function reads the port of an address and returns `None` when there is none:

```scala
import wvlet.uni.test.*

// "localhost:8080" -> Some(8080), and None for text without a port
// BUG: throws when the text after the colon is not a number (fixed below)
def parsePort(address: String): Option[Int] =
  val colon = address.indexOf(':')
  if colon < 0 then None
  else Some(address.substring(colon + 1).toInt)

class ParsePortTest extends UniTest:
  test("read the port") {
    parsePort("localhost:8080") shouldBe Some(8080)
    parsePort("localhost") shouldBe None
  }

  test("never throw on any text") {
    fuzzString("parse-port").withSeeds("localhost:8080") { text =>
      parsePort(text)
    }
  }
```

`"parse-port"` names the fuzz test, `withSeeds` gives it valid samples, and the block is
the code to fuzz. A run tries 1,000 edited inputs. This one fails after a few. The report, without
its last lines:

```text
  - never throw on any text: Fuzz target parse-port failed on input 4
    with java.lang.NumberFormatException: For input string: ""
  input (1 bytes, reduced from 21): 3a
  as text: ":"
  seed=976828127829125 (replay with -- --fuzz-seed 976828127829125 --fuzz-iterations 3, or UNI_FUZZ_SEED=976828127829125 UNI_FUZZ_ITERATIONS=3)
  crash_id: java.lang.NumberFormatException@...
  saved to target/fuzz/parse-port/crash-af63b74c8601adad
```

| Line | Meaning |
|------|---------|
| `failed on input 4` | The fourth input made `parsePort` throw `NumberFormatException` |
| `reduced from 21` | UniTest reduced the 21-byte failing input to one byte, `3a` in hex |
| `as text: ":"` | The input to look at: an address that ends right after the colon |
| `seed=...` | Add these options after `testOnly *MyTest` to try the same inputs again |
| `saved to ...` | The failing input as a file, which you can keep as a regression test |

The fix is to return `None` when the text after the colon is not a number:

```scala skip
  else address.substring(colon + 1).toIntOption
```

### Which kind of test to use

| | You write | Best for |
|---|-----------|----------|
| Example-based | An input and the expected answer | Specific behavior, and bugs you already fixed |
| Property-based | A rule about every input | Logic over typed values: lists, numbers, case classes |
| Fuzz | A sample input | Parsers and anything that reads outside input |

Start with examples, then add a property or a fuzz test where an unexpected input would
cause harm. For corpus replay and options, see [Fuzz Testing](./fuzzing).

## Where to go next

| Page | What it covers |
|------|----------------|
| [Assertions](./assertions) | Examples of every check |
| [Organizing Tests](./organizing) | Nested tests, skip/pending/flaky, platform detection, and tags |
| [Fixtures & Lifecycle](./fixtures) | Test arguments from a Design, hooks, and reusable fixtures |
| [Async Tests](./async) | `Rx` and `Future` test bodies, and subscription leaks |
| [Testing Error Paths](./logs) | `captureLogs`, `captureStdout`, and `captureStderr` |
| [Comparing Results](./results) | Rows in any order, NULL equality, and float tolerance |
| [Property-Based Testing](./property) | `forAll`, generators, and shrinking |
| [Fuzz Testing](./fuzzing) | `fuzz`, `fuzzString`, and `fuzzGen`, with corpus replay and reduction |
| [Running Tests](./running) | sbt commands, test output, and log capture |

To test Scala.js UI components in a real browser, see [DOM Testing](../dom/testing)
and the [sbt-uni-playwright Plugin](../build/sbt-uni-playwright).

## Cross-platform support

| Feature | JVM | Scala.js | Scala Native |
|---------|:---:|:--------:|:------------:|
| Basic assertions | ✓ | ✓ | ✓ |
| Nested tests | ✓ | ✓ | ✓ |
| Flaky tests | ✓ | ✓ | ✓ |
| Property-based testing | ✓ | ✓ | ✓ |
| `captureLogs` from other threads | ✓ | - | ✓ |
| IDE integration | ✓ | - | - |
