# Use Playwright 1.66.1 in Uni's own build

## Goals

- Uni's browser tests run with Playwright 1.66.1 (Chromium 161), from the released 2026.12.12 plugins.
- The CI crash when a popup opens during a poll stops, and CI runs the native WebMCP test that it skips today.

## Background

- `project/plugin.sbt` pins Uni's released plugins at 2026.12.0, which bundle Playwright 1.49 (Chromium 131).
- 2026.12.12 bundles 1.66.1. It doesn't have the runner fix of wvlet/uni#1511, but with 1.66.1 the crash did not occur in 1,212 polls during 2,146 popups (137 of 1,235 polls failed with 1.49).

## Design

- Lane: Express. A dependency bump with test and doc updates; no library code changes.
- One `UNI_PLUGIN_VERSION` bump, which also moves `sbt-uni` and `sbt-uni-crossproject`.
- `project/plugin.sbt` gets the `repo.wvlet.org` resolver, because 2026.12.12 isn't on Maven Central. It is Uni's own repository, which the docs already tell users to add.
- Every npm `playwright@` pin matches the runtime's version.
- Goldens are regenerated for macOS and Linux, and each changed image is compared with the old one. Only rendering changes of the new Chromium are accepted. Tolerances stay as they are.
- `run-with-chrome.sh` goes away once the CI log shows the WebMCP test running.

## Alternatives and Why Not?

- Wait for a release with wvlet/uni#1511: CI keeps crashing until then, and 1.66.1 alone avoids the crash.
- Copy 2026.12.12 to Maven Central instead of adding the resolver: a public release, limited by a monthly quota, and the next bump would need it again.
