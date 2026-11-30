# uni-ui components in the `uni` module

## Context

`2026-11-05-uni-ui-css-components.md` put the components in their own Scala.js artifact, mainly so that `uni.js` users would not get code and a CSS file they don't want. Since then `2026-11-22-parquet-in-uni.md` settled that modules split only to isolate a dependency and that the linker handles size. `uni-ui` depends only on `uni.js`, and `UiAgentApi` is already in `uni`. Plan: `plans/2026-11-30-merge-uni-ui.md`.

`fullLinkJS` output of `uni-npm` (no UI), `examples/web-ui` (uni-dom only), and `examples/ui-gallery` kept its size (raw and gzip) before and after the move, and the non-UI files differed at most in method order, so apps pay nothing for components they don't use.

## Decision

- `wvlet.uni.ui` and `uni-ui.css` move to `uni/.js`, with packages, resource path, class names, and tokens unchanged. The `uni-ui` artifact is removed with no alias or relocation. "uni-ui" remains the name of the component library.
- The browser tests and screenshot goldens are the unpublished `uni-ui-test`, because they need Playwright while `uni.js` tests run on Node.
- `uniUiCss` copies only when `uniUiCssFile` is set. The stylesheet is now on every Scala.js app's classpath, so its presence no longer says the app wants it. The key has no default and the task reads `uniUiCssFile.?`, so existing `uniUiCssFile := file` settings still work. The task warns when an old `target/uni-ui.css` is left behind.
- uni-ui's full Scaladoc is no longer published: `uni.js` uses `minimizeJavadoc`, as for `wvlet.uni.dom`. The guides and the gallery's API lists (read from TASTy) document the components.

## Alternatives

- **Keep the artifact.** Its benefits are published Scaladoc, a smaller `uni` jar at build time, and faster recompiles of `uni.js`; the linked app is the same.
- **An empty `uni-ui` that depends on `uni`.** It would avoid duplicate classes when an app upgrades only `uni`, but Uni makes breaking changes without aliases.
- **Scaladoc for only the JS-only packages.** Possible later, as `2026-11-16-minimize-js-native-javadoc.md` notes.

## Consequences

- Apps remove the `uni-ui` dependency. An old `uni-ui` jar next to a new `uni` duplicates classes, so release notes must say so.
- The Scala.js `uni` jar grows from 17.75 MB to 20.21 MB; JVM and Native jars are unchanged.
- Linked size relies on the components having no top-level exports or module imports. Keep it that way: code in `wvlet.uni.ui` must not add `@JSExportTopLevel`.
- `ColorScheme derives StorageCodec` now compiles in the same run as the inline `StorageCodec.derived`, which crashed scalac 3.9.0 in erasure, and only in a clean compile. The inlined body therefore passes plain lists to a non-inline helper. Check changes to inline code that `wvlet.uni.ui` uses with a clean compile: an incremental one, or sbt's disk cache, hides such crashes.
