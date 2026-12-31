# sbt-uni-playwright plugin

`sbt-uni-playwright` runs your Scala.js tests in a real browser through
[Playwright](https://playwright.dev/java/): headless Chromium, Firefox, or WebKit. The browser runs
ES modules and has a full DOM. Chromium is also the Electron renderer, so the same tests cover web
and Electron app code.

The plugin sets `Test / jsEnv` to the Scala.js
[`JSEnv`](https://www.scala-js.org/doc/project/js-environments.html) in `uni-jsenv-playwright`. It
also has a task that downloads the browsers ahead of time.

::: tip No Node.js required
Java Playwright bundles its own driver and downloads browsers when needed. You don't need Node.js or
the npm `playwright` package to run the tests.
:::

::: warning sbt 2.x and Scala.js only
The plugin runs on sbt 2.x only, and is for Scala.js projects.
:::

## Installation

In `project/plugins.sbt`, add the Scala.js plugin and this one:

```scala
// project/plugins.sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
addSbtPlugin("org.scala-js"  % "sbt-scalajs"        % "1.23.0")
addSbtPlugin("org.wvlet.uni" % "sbt-uni-playwright" % "__UNI_VERSION__")
```

`UniPlaywrightPlugin` isn't triggered automatically. Enable it with `ScalaJSPlugin` on each Scala.js
project that tests in a browser:

```scala
import org.scalajs.linker.interface.ModuleKind

lazy val app = project
  .enablePlugins(ScalaJSPlugin, UniPlaywrightPlugin)
  .settings(
    // Recommended: build ES modules so modern npm/ESM packages work.
    scalaJSLinkerConfig ~= { _.withModuleKind(ModuleKind.ESModule) }
  )
```

`test` now launches a browser:

```
sbt> app/test
```

::: tip sbt 2.x dependencies
On sbt 2.x, `%%` adds the Scala.js platform suffix (`_sjs1`). Use `%%` for your Scala.js library
dependencies.
:::

## Testing uni-dom components

To render `uni-dom` components and simulate clicks, typing, and pointer drags, mix in
`DomTestSupport` from `uni-test` (Scala.js). It unmounts what each test rendered:

```scala
import org.scalajs.dom
import wvlet.uni.dom.testing.*

class CounterTest extends DomTestSupport:
  test("clicking +1 increments the counter") {
    val m = mount(Counter())
    fireEvent.click(m.getByText("+1"))
    m.text shouldContain "count=1"
  }

  test("onMount wiring") {
    val m = mount(AutoFocusInput())
    // onMount runs a step after mount returns
    settle().map { _ => dom.document.activeElement shouldBe m.get("input") }
  }
```

`fireEvent` also has `pointerDown`, `pointerMove`, and `pointerUp`, which take `clientX`,
`clientY`, `pointerId`, and `pointerType`. For a key pressed during IME composition, use
`keyDown(..., isComposing = true)`.

## Configuration

Choose the browser, and whether it shows a window, with these settings:

```scala
uniPlaywrightBrowser  := "chromium" // or "firefox" / "webkit"
uniPlaywrightHeadless := true
```

| Setting                  | Type          | Default      | Description                                              |
| ------------------------ | ------------- | ------------ | -------------------------------------------------------- |
| `uniPlaywrightBrowser`   | `String`      | `"chromium"` | Browser for `Test / jsEnv`: `chromium`, `firefox`, `webkit` |
| `uniPlaywrightHeadless`  | `Boolean`     | `true`       | Run the browser without a visible window                 |
| `uniPlaywrightBrowsers`  | `Seq[String]` | the single `uniPlaywrightBrowser` | Browsers that `uniPlaywrightInstall` downloads |
| `uniPlaywrightScreenshotDir`   | `File`    | `target.value / "uni-playwright" / "screenshots"` | Where `screenshot` files and the actual and diff images of `expectScreenshot` are written |
| `uniPlaywrightSnapshotDir`     | `File`    | `src/test/screenshots` | Golden images for `expectScreenshot` |
| `uniPlaywrightUpdateSnapshots` | `Boolean` | `false` | Overwrite golden images instead of comparing. `UNI_PLAYWRIGHT_UPDATE_SNAPSHOTS=1` does the same |

## Installing browsers

Java Playwright downloads the browser on first use. To download and pin it ahead of time, for
example in CI, run `uniPlaywrightInstall`:

```
sbt> uniPlaywrightInstall
```

| Task                    | Description                                              |
| ----------------------- | ------------------------------------------------------- |
| `uniPlaywrightInstall`  | Download and pin the configured Playwright browsers     |

::: tip CI on Linux
On a Linux runner, install the browser's OS libraries too. Pin the npm CLI to the Playwright
version that the runtime uses, so the cached build matches:

```
pnpm dlx playwright@1.66.1 install --with-deps chromium
```
:::

## Screenshots and visual regression

Tests in the browser can call Playwright through `wvlet.uni.test.playwright.Playwright`, in
`uni-test` for Scala.js. Each call returns a lazy `Rx` that sends the command when it runs. Return
the `Rx` from the test body, and chain steps with `flatMap` or a `for` comprehension:

```scala
import wvlet.uni.test.UniTest
import wvlet.uni.test.playwright.Playwright

class DialogTest extends UniTest:
  test("dialog renders") {
    mountDialog()
    Playwright.expectScreenshot("dialog-open", selector = "#dialog")
  }
```

| Method | Description |
| ------ | ----------- |
| `screenshot(name, selector = "", fullPage = false): Rx[String]` | Write `<name>.png` to the screenshot directory and return its absolute path |
| `expectScreenshot(name, selector = "", fullPage = false, maxDiffPixelRatio = 0.0, threshold = 0.1): Rx[Unit]` | Compare with the golden image `<name>-<browser>-<os>.png` in the snapshot directory |
| `isAvailable: Boolean` | Whether the page runs under a compatible Playwright JSEnv |

- `name` may contain only letters, digits, `.`, `_`, and `-`.
- A pixel differs when any color channel differs by more than `threshold × 255`. The test fails
  when the ratio of differing pixels exceeds `maxDiffPixelRatio`, or when the image size changed.
  On failure, the plugin writes `<name>-actual.png` and, if the sizes match, `<name>-diff.png`, with
  differences in red, to the screenshot directory.
- If the golden image is missing, the plugin writes it from the actual screenshot and fails the
  test. Review and commit the image, then run the test again.
- Golden names include the browser and the OS (`linux`, `darwin`, `win32`), because font rendering
  differs across them. Generate the golden images for CI on the CI OS.
- To accept intended changes, run once with `uniPlaywrightUpdateSnapshots := true` or
  `UNI_PLAYWRIGHT_UPDATE_SNAPSHOTS=1`.
- The viewport is 1280×720 with a device scale factor of 1.

Outside this JSEnv, for example on Node.js, the calls fail with an error. To skip instead, check
`Playwright.isAvailable`.

## Trusted input and viewport

Events created with `dispatchEvent` have `isTrusted = false`. They skip default actions such as
moving focus, inserting text, or submitting a form on Enter. These methods drive the browser
through Playwright instead, so the page gets real input:

```scala
test("submits on Enter") {
  mountForm()
  for
    _ <- Playwright.click("#name")
    _ <- Playwright.typeText("uni")
    _ <- Playwright.press("Enter")
  yield submitted shouldBe true
}

test("collapses the menu on narrow screens") {
  mountMenu()
  Playwright.withViewportSize(500, 800) {
    Playwright.expectScreenshot("menu-narrow", selector = "#menu")
  }
}
```

| Method | Description |
| ------ | ----------- |
| `click(selector, timeoutMillis = 5000): Rx[Unit]` | Click the matching element |
| `hover(selector, timeoutMillis = 5000): Rx[Unit]` | Move the mouse over the matching element (`:hover` applies) |
| `fill(selector, text, timeoutMillis = 5000): Rx[Unit]` | Replace the value of an input, textarea, or contenteditable element |
| `typeText(text): Rx[Unit]` | Type `text` key by key into the focused element |
| `press(key): Rx[Unit]` | Press a key or a key combination on the focused element, such as `"Enter"` or `"Control+A"` |
| `setViewportSize(width, height): Rx[(Int, Int)]` | Resize the viewport and return the previous size |
| `withViewportSize(width, height)(body: Rx[A]): Rx[A]` | Run `body` at that size, then restore the previous size |

- Selectors are [Playwright selectors](https://playwright.dev/java/docs/locators), CSS by default.
  A selector that matches more than one element fails.
- Element commands wait up to `timeoutMillis` for the element to be visible, stable, and enabled.
- All tests in a run share one page, so a viewport change persists. Prefer `withViewportSize`,
  which restores the 1280×720 size that screenshots expect.

## Failure artifacts

On an uncaught JS error, the environment saves a screenshot and a Playwright trace under
`target/uni-playwright`. It logs the command that opens the trace:

```
npx playwright show-trace target/uni-playwright/trace-<n>.zip
```

## Use the JSEnv without the plugin

To set `Test / jsEnv` yourself, add the library to `project/plugins.sbt`:

```scala
libraryDependencies += "org.wvlet.uni" %% "uni-jsenv-playwright" % "__UNI_VERSION__"
```

Then set the environment. sbt 2.x caches task results, and a `JSEnv` isn't serializable, so wrap
it in `Def.uncached`:

```scala
import wvlet.uni.jsenv.playwright.PlaywrightJSEnv

Test / jsEnv := Def.uncached(new PlaywrightJSEnv("chromium", headless = true))
```

For more options, build it from a `PlaywrightConfig`:

```scala
import wvlet.uni.jsenv.playwright.{PlaywrightConfig, PlaywrightJSEnv}

Test / jsEnv := Def.uncached(
  new PlaywrightJSEnv(
    PlaywrightConfig()
      .withBrowserName("webkit")
      .withHeadless(true)
      .noArtifactCapture
  )
)
```

| `PlaywrightConfig` field      | Type          | Default                | Description                                       |
| ----------------------------- | ------------- | ---------------------- | ------------------------------------------------- |
| `browserName`                 | `String`      | `"chromium"`           | `chromium`, `firefox`, or `webkit`                |
| `headless`                    | `Boolean`     | `true`                 | Run without a visible window                       |
| `captureArtifactsOnFailure`   | `Boolean`     | `true`                 | Save a screenshot and a trace on an uncaught JS error |
| `artifactDir`                 | `Path`        | `target/uni-playwright`| Where failure artifacts are written               |
| `launchArgs`                  | `List[String]`| `Nil`                  | Extra browser CLI flags appended to the defaults  |
| `screenshotDir`               | `Path`        | `target/uni-playwright/screenshots` | Where screenshots and the actual and diff images are written |
| `snapshotDir`                 | `Path`        | `src/test/screenshots` | Golden images                                     |
| `updateSnapshots`             | `Boolean`     | `false`                | Overwrite the golden images instead of comparing  |

Each field has a `withXxx(...)` setter. `noArtifactCapture` turns off artifact capture.
