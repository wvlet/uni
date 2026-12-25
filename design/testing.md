# Testing

This page owns what belongs in uni-test, how to run the integration tests that need a server, and how to tell a CI flake from a real failure. Writing tests is covered in [`.github/instructions/unitest.instructions.md`](../.github/instructions/unitest.instructions.md); the Lean specs in [`spec/lean/README.md`](../spec/lean/README.md).

## What goes in uni-test

- A utility joins uni-test only when Uni's own tests use it. Query oracles (TLP, NoREC, optimizer ablation) live in Wvlet.

## Running tests

- sbt 2 can replay test results from its disk cache: a full run that reports `cached N` equal to the total ran nothing. After changing shared code, run the affected suites with `testOnly` and check that `cached` is 0.
- The nightly Fuzz workflow (`.github/workflows/fuzz.yml`) runs every fuzz target of the `*FuzzTest` suites of `uniJVM` for two minutes each with a fresh seed, and uploads crash files as an artifact. Name a new fuzz suite `*FuzzTest` so that it joins the nightly run: the `rest` group takes every suite that the other groups don't. A group must finish within its step's 50 minutes (about 20 targets), so move suites to a new group, and exclude them from `rest`, before it grows past that.
- In a full `projectJVM/test` run, `MiniReplTest` can fail with `NoClassDefFoundError` for a Scala library class and stop the run. Run it alone to confirm, then run the remaining projects separately.
- `MarkdownRoundTripTest` runs every CommonMark and GFM spec example, and its own footnote examples, with `\n`, `\r\n`, and `\r` line breaks and with no final line break. Unedited output must match the input byte for byte, and fully rewritten output must render the same HTML. The three examples where one tab is shared between a container prefix and an indented code block are known exceptions.

## Object store integration tests

Each suite runs only when its environment variables are set; CI's JVM job starts the servers with pinned, checksum-verified downloads (`.github/workflows/test.yml`).

| Store | Server | Variables |
| --- | --- | --- |
| S3 | Versity S3 Gateway (`versitygw ... posix <dir>`, a subdirectory per bucket; it verifies SigV4) | `UNI_S3_TEST_ENDPOINT`, `_ACCESS_KEY`, `_SECRET_KEY`, `_BUCKET` |
| GCS | fake-gcs-server (`-scheme http -backend memory`; checks no credentials) | `UNI_GCS_TEST_ENDPOINT`, `UNI_GCS_TEST_BUCKET` |
| Azure | Azurite (checks Shared Key and SAS; OAuth needs HTTPS, so Entra ID is unit-tested only) | `UNI_AZURE_TEST_CONNECTION_STRING=UseDevelopmentStorage=true`, `UNI_AZURE_TEST_CONTAINER` (default `uni-test`) |

- MinIO no longer publishes binaries or official images; use versitygw for S3.
- Azurite runs without Docker: install the pinned `azurite` npm package with `--ignore-scripts` and run `node node_modules/azurite/dist/src/blob/main.js --blobHost 127.0.0.1 --blobPort 10000 --location <dir>`.
- Uni's HTTP client retries 499 by default, and GCS answers 499 for a cancelled upload: send a request whose expected answer is retryable through `noRetry`.

## Unity Catalog live check

- `UnityCatalogLiveTest` writes external Delta tables (every write mode) through a running open-source Unity Catalog, on a `file:` root and on versitygw through an S3-compatible external location, then drops them. It skips without `UNI_UC_TEST_URI`, so the default run never needs a server.
- `.github/scripts/uc-live-check.sh` registers the storage credential and external location (a second run reuses them), runs the test, and with `UC_CLI` reads each table back through `bin/uc table read` (Delta Kernel). The server needs `UC_SERVER_CREDENTIAL_ENCRYPTION_KEY` and `UC_SERVER_S3_COMPATIBLE_STORAGE_STATIC_KEY_VENDING=static-key`.
- CI runs it only on dispatch or a pull request labeled `uc-live` (`.github/workflows/unity-catalog-live.yml`, the v0.8.0 image by digest). OSS UC publishes no server tarball; without Docker, build v0.8.0 with `build/sbt server/package cli/package` and run `bin/start-uc-server`.
- Databricks is not covered; nobody has run the test against a workspace.

## Live LLM API tests

Loopback tests repeat what the vendor's documentation says. These suites call real models, and check that no field of a reply is lost. Run them after a change in `wvlet.uni.ai`, `anthropic`, or `openai`. They skip without their settings, and CI doesn't run them, since every run is billed (a few cents with small models) and replies vary.

| Suite | Covers | Settings |
| --- | --- | --- |
| `AnthropicLiveTest` | `AnthropicClient` | `UNI_ANTHROPIC_TEST_*` |
| `OpenAIResponsesLiveTest` (JVM) | `OpenAIClient`, Responses API | `UNI_OPENAI_TEST_*` |
| `LlmClientLiveTest` | `LlmClient` agent loops, and one vendor's request served by another | both |

```bash
export UNI_ANTHROPIC_TEST_API_KEY_FILE=~/keys/anthropic   # or UNI_ANTHROPIC_TEST_API_KEY
export UNI_ANTHROPIC_TEST_BASE_URL=https://api.anthropic.com
export UNI_ANTHROPIC_TEST_MODEL=claude-haiku-5-5
export UNI_ANTHROPIC_TEST_OTHER_MODELS=                   # other vendors' models, if a gateway serves them on /v1/messages
export UNI_OPENAI_TEST_API_KEY_FILE=~/keys/openai         # or UNI_OPENAI_TEST_API_KEY
export UNI_OPENAI_TEST_BASE_URL=https://api.openai.com/v1
export UNI_OPENAI_TEST_MODELS=gpt-6-luna
./sbt "uniJVM/testOnly *LiveTest"
```

- With `./sbt --client`, tests see the environment of the running server. Shut it down after changing a setting. A key file is read at each run, so a rotated key needs no restart.
- Assert shapes and round trips, not wording. A 429, a timeout, or a 5xx is not a library defect.
- For each defect, add an offline test with a hand-written fixture. Never commit a captured reply: it holds real ids and encrypted reasoning.

## Browser tests

- `RxElement.onMount` runs from a MutationObserver after insertion. Wait before interacting with anything that `onMount` sets.
- Wait for the event the code depends on, such as `waitFrame()` for frame operators, never a fixed delay: CI runners can take over 100 ms to draw a frame.
- The `Playwright` element commands of uni-test wait 5 s by default, shorter than Playwright's 30 s, because a waiting command pauses the test run's console output.
- The JSEnv polls Chromium with a plain CDP `Runtime.evaluate` (`PageBridge`, in releases after 2026.12.12), not `page.evaluate`: `window.open` blocks the page while Playwright attaches, and Chromium can then collect the promise that `page.evaluate` waits for, after the call ran.
- `Playwright.click` leaves the real mouse where it clicked, and suites share one page, so an element of a later suite that appears there gets `pointerenter`. On a slow runner this paused a toast's timer for good. Set `pointer-events: none` on the element when hover would change the result.
- Installing a Playwright version deletes the cached browsers of versions that no live installation refers to, which can break another checkout's tests. Set `PLAYWRIGHT_SKIP_BROWSER_GC=1` for the install and for the sbt server.
- Tests load no app CSS such as `gallery.css`, so geometry that depends on it differs from the real page.
- Headless Chromium uses overlay scrollbars, so a scrollbar strip that users see is invisible there. Assert computed styles (`scrollbar-width`) instead of headless geometry, and check scroll layouts with real scrollbars (launch with `ignoreDefaultArgs: ['--hide-scrollbars']`).
- To check ui-gallery docs embeds, run `./sbt exampleUiGallery/galleryDocs` before `pnpm docs:build` (otherwise the build fails on a dead `/gallery/index` link), and restart `pnpm docs:preview` after a rebuild (the old server answers 404 for new asset hashes).

## The HTTP reader mutants

- `spec/lean/mutants/mutate_http_reader.py` plants bugs into `SocketHttpProtocol.scala` by exact text, and CI doesn't run it. After editing the HTTP reader, check that every mutant's `old` text still occurs exactly once, retarget broken ones in the same PR, and run `python3 -I spec/lean/mutants/mutate_http_reader.py` (every mutant should be killed). With `--fuzz` it scores `HttpReaderFuzzTest`, whose expected baseline is 8 of 18.

## Flakes and real failures

Rerun the failed job (`gh run rerun <id> --failed`) only when the log matches an infrastructure flake:

- HTTP 429 from repo1.maven.org while sbt or a plugin downloads; `Unresolved dependencies` for Uni's own sbt plugins at startup.
- `sbt server did not start within 300 seconds` in a scripted test job; `hashFiles(...) failed` in the setup-sbt cache step.
- `RunTerminatedException` in a Scala.js job when Playwright's browser died.
- Drag-autoscroll tests (`CollectionTest`, `BehaviorTest`) on slow runners; a fresh push is a more reliable retry than a rerun. `UUIDv7Test`'s 50 ms window.

Investigate instead of rerunning:

- A scripted test whose log contains `Cause of test exception`: the first `[error]` lines are sbt launcher warnings.
- `SocketServerStabilityTest` thread counts and `OpfsTest` writes: their flakiness was fixed, so a failure is a real leak or race.
- `RunTerminatedException` with "Execution context was destroyed" in a Scala.js job: the page really navigated.
- `gh pr checks --required` lists nothing on this repository; watch all checks and the PR's `mergeStateStatus`.
