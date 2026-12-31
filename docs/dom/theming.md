---
description: Theme uni-ui with light and dark color schemes and --uni-* CSS variables, without touching Scala code.
---

# Theming

`uni-ui.css` draws every component from `--uni-*` CSS variables: colors, corner radii, and fonts.
Set the variables in your own CSS to restyle the whole app, with no Scala changes. The examples on
this page are live. To see their code, open them in the
[gallery](/gallery/index.html#/theming){target="_self"}.

## Light and dark

`uni-ui.css` reads `data-theme` on `<html>`. `light` or `dark` sets the scheme. Without the
attribute, the scheme follows the OS setting. `ColorScheme` sets the attribute from an `Rx`:

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import scala.language.implicitConversions

val scheme = Storage.local("app.colorScheme", ColorScheme.System)
ColorScheme.bind(scheme)
scheme := ColorScheme.Dark
```

## Your brand color

Set the accent variables after `uni-ui.css`. `color-mix` derives the soft halo and the focus ring
from the accent, so one color sets them all:

```css
:root {
  --uni-accent: #6d28d9;
  --uni-accent-2: #8b5cf6;
  --uni-accent-soft: color-mix(in srgb, var(--uni-accent) 14%, transparent);
  --uni-focus: color-mix(in srgb, var(--uni-accent) 45%, transparent);
}
```

The primary button's gradient runs from `--uni-accent` to `--uni-accent-2`. Accent badges and the
halo of a focused field follow the accent too:

<UiGallery story="theming/accent" embed height="360px" />

## Dark values

A plain `:root` rule applies in both schemes, because your CSS is outside the `uni` layer and
overrides both of uni-ui's blocks. To give the dark scheme its own colors, repeat the two
selectors of `uni-ui.css`, one for the OS preference and one for `data-theme="dark"`:

```css
@media (prefers-color-scheme: dark) {
  :root:not([data-theme='light']) {
    --uni-accent: #a78bfa;
    --uni-accent-2: #c4b5fd;
    --uni-accent-fg: #1a0b2e;
  }
}

:root[data-theme='dark'] {
  --uni-accent: #a78bfa;
  --uni-accent-2: #c4b5fd;
  --uni-accent-fg: #1a0b2e;
}
```

## Themed regions

Custom properties inherit, so variables set on an element theme only the components inside it,
such as a dark sidebar in a light app. Each card below sets its own surface, text, and accent
variables:

```css
.sidebar {
  color-scheme: dark;
  --uni-surface: #141826;
  --uni-fg: #e6e9f5;
  --uni-line: #2f3752;
  background: var(--uni-surface);
  color: var(--uni-fg);
}
```

<UiGallery story="theming/palettes" embed height="420px" />

The browser resolves a variable defined with `var()`, such as the `color-mix` halo above, where
it is declared. When a region changes `--uni-accent`, declare `--uni-accent-soft` and `--uni-focus` on
the region too.

## Code colors

`CodeEditor` and `SyntaxHighlighter` color each token with a `--uni-code-*` variable. To
switch all of them at once, set `data-code-theme` on `<html>`, or on any element around your
editors:

```html
<html data-code-theme="solarized">
```

| Value | Palette |
|-------|---------|
| (none) | Uni's default colors |
| `vivid` | Saturated colors, close to common desktop-editor defaults |
| `solarized` | Based on Ethan Schoonover's Solarized accent hues, darker in light mode for contrast |
| `quiet` | Low-chroma colors that keep comments, strings, and keywords apart |

Each preset has light and dark values and follows `data-theme` like the rest of uni-ui. Presets set
only code colors, so editors keep your app's surface and border. To change one color of a preset,
set its variable in your own CSS. A rule on the preset alone applies in both schemes, so repeat
the dark value for the OS setting and for `data-theme="dark"`, as in [Dark values](#dark-values).
Each selector lists both forms, for the attribute on `<html>` and on an element inside it:

```css
[data-code-theme='solarized'] {
  --uni-code-comment: #4f6066;
}
@media (prefers-color-scheme: dark) {
  :root:not([data-theme='light'])[data-code-theme='solarized'],
  :root:not([data-theme='light']) [data-code-theme='solarized'] {
    --uni-code-comment: #93a1a1;
  }
}
:root[data-theme='dark'][data-code-theme='solarized'],
:root[data-theme='dark'] [data-code-theme='solarized'] {
  --uni-code-comment: #93a1a1;
}
```

The gallery's [Colors](/gallery/index.html#/colors){target="_self"} page has a picker that shows
each preset on its swatches and on a sample editor.

## Corners and text size

Radii and font sizes are variables too:

```css
:root {
  --uni-radius-sm: 8px;
  --uni-radius: 14px;
  --uni-radius-lg: 20px;
  --uni-font-size: 14px;
}
```

<UiGallery story="theming/shape" embed height="360px" />

## Variables

The gallery's [Colors](/gallery/index.html#/colors){target="_self"} page shows each color variable
below as a swatch, in light and dark, with its value. Click a swatch to copy its `var()`.

| Variable | Used for |
|----------|----------|
| `--uni-canvas`, `--uni-surface`, `--uni-panel`, `--uni-raised` | Backgrounds, from the window down to raised controls |
| `--uni-fg`, `--uni-muted`, `--uni-faint` | Text, from primary to placeholder |
| `--uni-line`, `--uni-hover`, `--uni-focus` | Borders, hover fills, and focus rings |
| `--uni-accent`, `--uni-accent-2`, `--uni-accent-fg`, `--uni-accent-soft` | The primary button gradient, its text, and the halo of focused fields and selected rows |
| `--uni-glow` | The dot of an accent badge, in both themes |
| `--uni-danger`, `--uni-danger-fg`, `--uni-danger-soft` | Danger buttons and invalid fields, the text of danger buttons, and the halo of invalid fields |
| `--uni-success`, `--uni-success-soft` | Success toasts and code editor markers, and a soft fill for your own UI |
| `--uni-warning` | Warning markers in the code editor |
| `--uni-overlay-shadow`, `--uni-backdrop` | Overlay shadows and the dialog backdrop |
| `--uni-tooltip-bg`, `--uni-tooltip-fg` | Tooltip colors |
| `--uni-code-keyword`, `--uni-code-string`, and the other `--uni-code-*` colors | Code token colors, the cursor line, and matching brackets. See [Code colors](#code-colors) |
| `--uni-z-popover`, `--uni-z-dialog`, `--uni-z-toast` | Stacking order of popovers and menus, dialogs, and toasts and tooltips |
| `--uni-radius-sm`, `--uni-radius`, `--uni-radius-lg` | Corner radii |
| `--uni-font-sans`, `--uni-font-mono`, `--uni-font-size`, `--uni-font-size-sm` | Fonts |

## Style one part

Every rule in `uni-ui.css` is in the `uni` cascade layer, so your own CSS overrides it without
`!important`. See [Loading uni-ui.css](./#loading-uni-ui-css). To style one part of a component,
select its [`data-slot`](./changes#parts). Select its state through ARIA or `data-state` attributes:

```css
[data-slot='button'] {
  text-transform: uppercase;
  letter-spacing: 0.06em;
}
[data-slot='badge'] {
  border-radius: 999px;
}
[data-slot='tab'][aria-selected='true'] {
  color: var(--uni-accent);
  font-weight: 600;
}
```

<UiGallery story="theming/parts" embed height="300px" />
