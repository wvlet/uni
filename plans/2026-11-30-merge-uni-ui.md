# Merge uni-ui into uni

## Goals

- Scala.js users get the UI components with the one `uni` dependency, like everything else in Uni that needs no outside library.
- Apps that don't use the components must not pay for them in linked JS.

## Background

- `adr/2026-11-05-uni-ui-css-components.md` kept `uni-ui` out of `uni.js` for three reasons: unwanted component code, an unwanted CSS file, and shared release terms. They already released together then, so the third was weak; the Parquet precedent and the measurements below answer the other two.
- `adr/2026-11-22-parquet-in-uni.md` moved about 23k lines into `uni`, because modules split only to isolate a dependency and the linker drops unused code. `uni-ui` is about 13.7k lines and depends only on `uni.js`.
- `wvlet.uni.ui.agent` already spans both artifacts, by the choice in `adr/2026-11-21-package-layout.md`: `UiAgentApi` is in `uni`.
- Link size, measured by moving the sources in a throwaway clone of 69b8a928 and rerunning `fullLinkJS`. Each output file has the same SHA-1 before and after:

| App | Uses | Before (raw / gzip) | After |
|---|---|---|---|
| `npm`, `parquet.js` | no UI | 5,951,390 / 794,613 | identical |
| `npm`, internal module | no UI | 1,880,532 / 275,620 | identical |
| `web-ui` | uni-dom only | 1,224,551 / 188,267 | identical |
| `ui-gallery` | components | 4,394,222 / 635,376 | identical |

- Those builds recompiled incrementally. A clean build of the PR has the same raw sizes for the non-UI apps, and their files differ only in the order of two `WvletLogger` methods in uni-core.
- The `uni` Scala.js jar, which is a build-time download, grows from 17.75 MB to 20.21 MB (+2.46 MB, 14%). JVM and Native sources are untouched.
- `uniUiCss` in sbt-uni copies the stylesheet whenever it is on the classpath. After the merge that would be every `uni.js` app using `UniPlugin`.

## Design

Lane: Standard. It removes a published artifact and changes packaging, which is an always-gate area.

- **User flow:** a Scala.js user drops `uni-ui` from `libraryDependencies`, keeps every import, upgrades sbt-uni, and sets `uniUiCssFile` if the build relied on its default. They know it worked when the app compiles and renders with its styles. If an old `target/uni-ui.css` is left and the setting is unset, the build warns. To back out, they return Uni and sbt-uni to the previous version and add `uni-ui` back. An older sbt-uni with the new `uni` still works; it just copies the file for every app.
- The sources and `uni-ui.css` move to `uni/.js` with packages and resource path unchanged. The stylesheet keeps its name, as do class names and `--uni-*` tokens.
- The `uni-ui` artifact is removed with no alias or relocation, following the Parquet precedent.
- `uni-ui/` becomes `uni-ui-test/`, an unpublished project with the browser tests and screenshot goldens, like `uni-dom-test`. `uni.js` keeps its Node test environment.
- `uniUiCss` copies only when the app sets `uniUiCssFile`. The setting keeps its type and loses its default, so `uniUiCssFile := ...` still works. Apps relying on `target/uni-ui.css` must set it.
- Release notes tell users to remove `uni-ui`: an old jar left beside a new `uni` puts two copies of the same classes on the classpath.
- uni-ui's full Scaladoc is no longer published, as for `wvlet.uni.dom`; the guides and gallery document it. This amends `adr/2026-11-16-minimize-js-native-javadoc.md`.
- Workflow filters and hard-coded paths follow the move, so a component change still rebuilds the gallery docs.
- Docs and the `uni` skill stop listing a second artifact, and "uni-ui" stays as the name of the component library. A new ADR supersedes the artifact decision in the 2026-11-05 ADR and keeps its CSS decisions.
- Tests cover the moved browser suites and goldens, the gallery and harness, the doc snippets, and scripted `ui-css` cases for set and unset `uniUiCssFile`.

## Alternatives and Why Not?

- **Keep the artifact.** Its remaining benefits are published Scaladoc, a smaller build-time jar and faster core recompiles; apps see no difference in linked size.
- **Publish an empty `uni-ui` that depends on `uni`.** It avoids the duplicate-class hazard on upgrade, but leaves an artifact to maintain; Uni makes breaking changes without aliases.
- **Run the browser tests inside `uni.js`.** One project has one test environment, and `uni.js` tests need Node.
- **Keep `uniUiCss` automatic.** Every `uni.js` app using `UniPlugin` would get a file it may not want.
