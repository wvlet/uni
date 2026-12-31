# Testing with UniTest

`uni-test` runs on JVM, Scala.js, and Scala Native and needs no other test
library.

```scala sbt
// build.sbt
libraryDependencies += "org.wvlet.uni" %% "uni-test" % "<version>" % Test
testFrameworks += new TestFramework("wvlet.uni.test.Framework")
```

Full reference: https://wvlet.org/uni/unitest.md (page list: https://wvlet.org/uni/unitest/llms.txt)

## Test class

Import the whole package: matchers such as `defined` and `empty` live next to
`UniTest`.

```scala
import wvlet.uni.test.*

class CalculatorTest extends UniTest:
  test("add") {
    (1 + 2) shouldBe 3
  }

  test("nested") {
    val x = 10
    test("double") { (x * 2) shouldBe 20 }   // reported as "nested / double"
  }
```

## Assertions

Use only these; ScalaTest/MUnit matchers do not exist here.

```scala
x shouldBe y                       // deep equality for Seq, Array, case classes
x shouldNotBe y
(n >= 1) shouldBe true             // comparisons: not `n should be >= 1`
opt shouldBe defined               // Option / collection non-empty
opt shouldBe empty
seq shouldContain elem
seq shouldBeInAnyOrder Seq(1L)     // any order; NULL = NULL, 1 = 1L, floats within 1e-9
str shouldContain "sub"
v shouldMatch { case Some(_: User) => }   // type/shape checks: not asInstanceOf
a shouldBeTheSameInstanceAs b
val e = intercept[IllegalArgumentException] { parse("bad") }
```

## Test control

```scala skip
test("jvm only") {
  if !isScalaJVM then skip("needs the JVM")   // also isScalaJS, isScalaNative
}
test("todo") { pending("not implemented yet") }
test("calls a remote service", Flaky) { ... }   // tag: failures become skipped
test("partly flaky") { flaky { ... } }
```

## Tags

Pass tags after the test name to group tests by layer, then select or skip a
group from sbt (see Running). Built-ins: `Integration`, `Smoke`, `Slow`,
`Flaky`, `UI`, and `Electron` (for Electron desktop apps).

```scala
case object Gpu extends TestTag("gpu")     // reusable custom tag

class LayeredTest extends UniTest:
  test("renders the toolbar", UI) {
    (1 + 1) shouldBe 2
  }
  test("hits the real database", Integration, Slow) {
    (1 + 1) shouldBe 2
  }
  test("trains on the GPU", Gpu, TestTag("nightly")) {
    (1 + 1) shouldBe 2
  }
```

Filters use the tag's name (`ui`, `slow`, `gpu`). Repeated `--tags` are ANDed,
and `--exclude-tags` wins over `--tags`. Tags apply to top-level tests; nested
tests run with their parent.

## Wiring with Design

Bind objects with `addDesign`, then take them as typed parameters of the test
body. Override bindings with test doubles (in-memory implementations, not
mocks).

```scala
class SignupServiceTest extends UniTest:
  addDesign(
    _.bindImpl[UserRepository, InMemoryUserRepository]
      .bindSingleton[SignupService]
  )

  test("sign up") { (service: SignupService) =>
    service.signup("alice").name shouldBe "alice"
  }
```

- Objects bound with `addDesign` are shared by the suite. Objects bound with
  `addTestDesign`, or not bound at all, are built for each test and closed
  after it, once a returned `Future` or `Rx` completes.
- Take `(session: Session)` to get the test's Design session itself.
- A body without parameters is a plain test and opens no session.

## Testing an HTTP or RPC server

Start the server on a free port inside the test and call it with the real
client. The block form stops the server afterwards.

```scala test
import wvlet.uni.http.Http
import wvlet.uni.http.rpc.RPCRouter

test("RPC round trip") {
  Http
    .server
    .withPort(0)
    .withRPCHandler(RPCRouter.of[UserService](UserServiceImpl()))
    .start { server =>
      val http = Http.client.withBaseUri(s"http://localhost:${server.localPort}").newSyncClient
      val client = UserServiceClient.SyncClient(http) // generated, see rpc.md
      client.getUser(1).name shouldBe "alice"
    }
}
```

## Testing error paths

A failing handler makes the server log a warning with a stack trace on a worker
thread. Wrap the test in `captureLogs`: the records are returned instead of
printed, so the test can assert that the error was logged.

```scala test
import wvlet.uni.http.{Http, HttpMaxRetryException, Request}
import wvlet.uni.http.Http
import wvlet.uni.rx.Rx

test("a failing handler returns 500 and logs the error") {
  val logs = captureLogs {
    Http
      .server
      .withPort(0)
      .withRxHandler(_ => Rx.exception(IllegalStateException("boom")))
      .start { server =>
        val http = Http.client.withBaseUri(s"http://localhost:${server.localPort}").newSyncClient
        // A 5xx throws HttpMaxRetryException once retries run out; noRetry fails fast
        val e = intercept[HttpMaxRetryException](http.noRetry.send(Request.get("/")))
        e.getMessage shouldContain "Internal Server Error"
      }
  }
  logs.warnings shouldContain "boom"
}
```

- `logs.warnings` / `logs.errors` / `logs.messages`: one message per line, plus
  a line with the exception; `logs.records` for the `LogRecord`s.
- Captures the test's thread and threads that run no suite (server workers,
  `Future` pools); never another suite's thread. Log levels are unchanged.
- `captureLogs[A] { ... }` captures only the logger of `A` and its children.
- The block must be synchronous. For a block that returns an `Rx` or `Future`,
  return `captureLogsAsync { ... }.map { logs => ... }` from the test.
- `captureStdout { ... }` / `captureStderr { ... }` return what the block printed
  with `println` / `Console.err` (not Java's `System.out`).
- Prefer these over `Logger.of[X].suppressWarnings { ... }`, which changes a
  global log level and asserts nothing.

## Reusable fixtures

Share servers, clients, or temp directories across suites with traits that call
`addDesign` (suite-wide) or `addTestDesign` (fresh in every test) from their
body. The calls compose in trait initialization order, a later binding of the
same type wins, and the Design session closes objects in reverse creation
order, so dependencies decide the shutdown order.

```scala
import wvlet.uni.http.{Http, HttpHandler, HttpServer, HttpSyncClient, Request, Response}
import wvlet.uni.http.Http

trait HttpServerFixture extends UniTest:
  addDesign(_.bindProvider[HttpHandler, HttpServer](h => Http.server.withPort(0).withHandler(h).start()))

trait HttpClientFixture extends HttpServerFixture:
  addDesign(
    _.bindProvider[HttpServer, HttpSyncClient](s =>
      Http.client.withBaseUri(s"http://localhost:${s.localPort}").newSyncClient
    )
  )

class GreetingApiTest extends HttpClientFixture:
  addDesign(_.bindInstance[HttpHandler](r => Response.ok(s"hello ${r.path}")))

  test("GET /ping") { (client: HttpSyncClient) =>
    client.send(Request.get("/ping")).contentAsString shouldBe Some("hello /ping")
  }
```

- **Do not write `trait F { this: UniTest => ... }`.** It compiles, but when two
  such fixtures override a hook, only the last one runs. A fixture that
  overrides a hook extends `UniTest` and calls `super.beforeAll` (and so on).
- An object that fails to build fails the test that needs it; the objects
  already built are still closed.
- Use `addTestDesign` instead of a `withX { ... }` loan helper, which closes too
  early when the body returns a `Future`.

Full guide: https://wvlet.org/uni/unitest/fixtures.md#reusable-fixtures

## Property-based tests

```scala test
import wvlet.uni.test.check.Gen

test("reverse twice") {
  forAll { (xs: List[Int]) => xs.reverse.reverse shouldBe xs }
}
test("positive") {
  forAll(Gen.posNum[Int]) { n => (n > 0) shouldBe true }
}
```

## Fuzz tests

A fuzz target replays seeds and `<corpusDir>/<target>/` files, then mutates
them byte by byte. Any exception other than the expected ones fails the test,
with a reduced input, the seed, and a crash file under `target/fuzz/`.

```scala test
import wvlet.uni.json.JSON
import wvlet.uni.json.JSONParseException

test("JSON parser rejects invalid input cleanly") {
  fuzzString("json-parse")
    .withSeeds("""{"a":[1,true]}""")
    .withExpectedCases { case _: JSONParseException => } { s => JSON.parseAny(s) }
}
```

Options start from the suite's `fuzzConfig`; share settings with
`override protected def fuzzConfig = super.fuzzConfig.withIterations(2000)`.
A target without a code block runs nothing, and fails its test (in an Rx or
Future callback, only when it is the returned value).

For a writer or a round trip, `fuzzGen` fuzzes over the values of a `Gen`
(the generators of `forAll`). The generator reads its random choices from the
mutated bytes, so failures are reduced and saved like byte inputs, and the
report shows the value:

```scala test
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.JSONString
import wvlet.uni.test.check.Gen

test("JSON strings read back the same") {
  fuzzGen("json-string-write", Gen.asciiStr) { s =>
    JSON.parseAny(JSONString(s).toJSON) shouldBe JSONString(s)
  }
}
```

Inputs that show a new feature are kept and mutated further: each distinct
expected-exception message counts (numbers and quoted text are ignored), and a
target can report states with
`fuzzFeature("label")`, which guides the search into deeper branches.

For trees and ASTs, `Gen.recursive(leaf)(child => branch)` builds finite
values (at most `size` branches, `maxDepth` deep), and failing trees reduce
toward leaves under `fuzzGen`. Byte reduction cannot remove a failing
subtree's ancestors, so add `.withShrink(Shrink.tree(children,
withChildren, local))` to `fuzzGen` to also report a `shrunk value:` (the crash file stays
the reduced bytes). `fuzzString` reduces text by lines, then tokens, then
bytes. The reducers (`Reduce.text`, `lines`, `tokens`, `bytes`, `shrink` in
`wvlet.uni.test.fuzz`) are public for reducing a saved failing input.

Set the budget in test code (`withIterations(n)`, `withTimeBudgetMillis(ms)`).
Only for a one-off long run or to replay a failure, use the test options
`--fuzz-seconds <n>` (per target), `--fuzz-iterations <n>`, and `--fuzz-seed <n>`,
as in `testOnly *JSONFuzzTest -- --fuzz-seconds 300`. A failure prints the options
that replay it. `UNI_FUZZ_SECONDS`, `UNI_FUZZ_ITERATIONS`, and `UNI_FUZZ_SEED` do
the same for a CI job. Test options win over them, and both win over code unless
the target sets `noEnvOverrides`. `withSlowInputMillis(ms)` fails on
inputs that run too long. A failure prints a `cp` command that keeps the
reduced input in the corpus directory.

Full guide: https://wvlet.org/uni/unitest/fuzzing.md

## Testing a uni-dom UI (Scala.js)

`uni-test` on Scala.js includes the uni-dom testing kit; no other test
dependency is needed. Run the tests in headless Chromium (also the Electron
renderer) with the `sbt-uni-playwright` plugin:

```scala sbt
// project/plugins.sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
addSbtPlugin("org.wvlet.uni" % "sbt-uni-playwright" % "<version>")

// build.sbt (Scala.js project)
lazy val app = project.enablePlugins(ScalaJSPlugin, UniPlaywrightPlugin)
```

`DomTestSupport` extends `UniTest` and unmounts everything `mount` rendered
after each test. Do not copy the trait into your app.

```scala skip
import org.scalajs.dom
import wvlet.uni.dom.testing.*

class EditorTest extends DomTestSupport:
  test("Enter sends; IME Enter does not") {
    val m   = mount(Composer(onSend))
    val box = m.get("textarea")
    fireEvent.input(box, "hello")
    fireEvent.keyDown(box, "Enter", isComposing = true) // confirms an IME conversion
    fireEvent.keyDown(box, "Enter")
  }

  test("drag the splitter") {
    val m = mount(Splitter(width))
    fireEvent.pointerDown(m.get("[role=separator]"), clientX = 300)
    fireEvent.pointerMove(dom.window, clientX = 350)
    fireEvent.pointerUp(dom.window, clientX = 350)
    width.get shouldBe 350
  }

  test("onMount wiring") {
    val m = mount(AutoFocusInput())
    // onMount runs a step after mount returns; return the Rx from the test
    settle().map { _ => dom.document.activeElement shouldBe m.get("input") }
  }
```

- Queries: `m.get(css)` (fails if absent), `m.querySelector(css)` (an `Option`), `m.queryAll(css)`, `m.getByText(...)`, `m.getByTestId(...)`;
  `m.text` and `m.html` read the rendered output.
- `fireEvent`: `click`, `dblclick`, `mouseDown`/`Up`/`Move`/`Over`/`Out`/`Enter`/`Leave`, `contextMenu` (each takes `clientX`, `clientY`, `button`, and modifier keys), `pointerDown`/`Move`/`Up`/`Cancel`/`Over`/`Out`/`Enter`/`Leave`,
  `input`, `change`, `setChecked`, `submit`, `focus`, `blur`, `keyDown`/`keyUp`/`keyPress`, `custom`.
- Rx updates re-render synchronously, so assert right after `fireEvent`. Use
  `settle()` only for `onMount` effects, and `awaitValue(rx)(p)` for values that
  arrive from browser events such as `resize`.
- `checkPattern(el, AriaPattern.Tabs).map(_ shouldBe empty)` checks a widget against its
  WAI-ARIA pattern (roles, states, names, keyboard); see [ui.md](ui.md#testing).

Full guide: https://wvlet.org/uni/dom/testing.md

## Running

```bash
sbt test
sbt "testOnly *SignupServiceTest"
sbt "testOnly *SignupServiceTest -- sign"        # top-level tests whose name contains "sign"
sbt "testOnly *SignupServiceTest -- sign*user"   # * stands for any text
sbt "testOnly * -- outer/inner"                  # nested tests, also */inner
sbt "testOnly * -- -l debug"                    # debug logging
sbt "testOnly * -- --tags integration"                 # only tagged tests
sbt "testOnly * -- --tags ui --tags slow"              # tagged both ui AND slow
sbt "testOnly * -- --exclude-tags slow"                # everything except slow
sbt "testOnly * -- --exclude-tags flaky"               # skip known-flaky tests
sbt "testOnly *FuzzTest -- --fuzz-seconds 300"         # one long fuzz run
```
