# Code color themes as CSS presets

## Goals

- Let an app pick a ready-made color theme for CodeEditor and SyntaxHighlighter output with one attribute, toward replacing Wvlet's Monaco playground with Uni.
- Keep every `--uni-code-*` token overridable, as today.

## Background

- User's direction (card, 2026-12-12), verbatim: "Themes: 'CSS presets' — ship a few named palettes in uni-ui.css selected by an attribute (e.g. data-code-theme="github", "one-dark", "solarized"; pick sensible names, avoid trademark-y names if unsure), each setting the --uni-code-* tokens in light and dark, plus a gallery picker. Apps can still override any token. No Scala CodeTheme API."
- uni-ui.css declares 15 code color tokens (keyword … bracket-match) three times: light on `:root`, dark under `prefers-color-scheme`, and dark under `:root[data-theme='dark']`.
- Every `TokenKind` maps to one token, so one palette fits all built-in languages.
- CSS attribute values and `--uni-*` tokens are public API (design/ui.md).

## Design

- Lane: UI — a styling addition with the direction already chosen; the prototype card decides.
- User flow: an app adds `data-code-theme="solarized"` to `<html>` (or to any element around its editors); every editor inside switches palette, and follows the light/dark scheme as before. Removing the attribute goes back to the default Uni palette.
- Presets: `vivid` (saturated colors close to the common VS-style editor defaults, familiar to Monaco users), `solarized` (Ethan Schoonover's palette, which has light and dark variants by design), and `quiet` (low-chroma, mostly comment/string/keyword contrast). No attribute keeps today's palette.
- Each preset sets all 15 `--uni-code-*` color tokens in light, OS dark, and explicit dark, so no token leaks from the default palette.
- Presets set only `--uni-code-*` tokens, not the editor background; Uni's surface stays, so editors match the rest of the app.
- Apps still override any single token with their own unlayered CSS.
- Gallery: a "Code theme" picker on the Colors page's Code group. It sets the attribute on the gallery's `<html>`, so swatches and every CodeEditor story show the preset; a short highlighted sample under the swatches shows it on real code.
- Docs: a "Code colors" section in Theming lists the presets and the attribute; the Variables table gains the `--uni-code-*` row.
- Tests cover that every preset sets every code color token in light and dark, and that the picker sets the attribute.

## Alternatives and Why Not?

- Scala `CodeTheme` API: ruled out by the user; CSS alone covers it and apps without Scala-side state can switch themes.
- `light-dark()` values in one block per preset: shorter CSS, but the Colors page would show `light-dark(…)` strings instead of colors, and the file uses per-scheme blocks everywhere else.
- Presets that also set the editor background: Solarized looks closer to the original, but an editor would stop matching the app's surfaces; apps can set the background themselves.
