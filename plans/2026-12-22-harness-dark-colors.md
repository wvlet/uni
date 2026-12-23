# Lighten the dark mode of uni-harness

## Goals

- The user finds dark mode "a bit too dark". Raise every dark surface so the app is easier to read, and keep it recognizably the same teal Uni theme.
- Light mode stays exactly as it is.

## Background

- The harness takes its dark colors from uni-ui's shared `--uni-*` tokens and adds a few of its own (rail, primary gradient, aurora).
- The current canvas is close to black (lightness L* 4), and the surfaces are only 0.6 to 5 L* apart, so rail, canvas, and cards run together. Borders have about 1.2:1 contrast.
- The faint text color, used for timestamps, hints, and section labels at 10 to 12 px, has 2.6 to 3.6:1 contrast. WCAG AA asks for 4.5:1.
- uni-ui documents overriding `--uni-*` in app CSS as the way an app restyles it.
- The terminal does not read those tokens. It uses the `TerminalTheme.uniDark` preset, with its own fixed background.

## Design

Lane: UI. This is a styling change on existing screens, with no new setting, flow, or saved state.

- **Reach: only uni-harness changes.** The harness overrides the dark `--uni-*` tokens in its own stylesheet. uni-ui, the ui-gallery, the docs, other apps, and the visual goldens keep today's colors.
- Same teal hue, higher lightness, and clearer steps between layers:

| Color | Now | Proposed |
| --- | --- | --- |
| Rail | `#050f12` | `#0d1c21` |
| Canvas | `#061114` | `#12242a` |
| Surface | `#0a1a1e` | `#172d34` |
| Raised | `#0f2429` | `#1e3841` |
| Border | 11% | 18% |
| Muted text | `#8aa4a9` | `#adc3c8` |
| Faint text | `#56706f` | `#98b0b5` |
| Accent | `#25a7c1` | `#4fc0d8` |
| Rail icons | `#6f9097` | `#98b0b5` |
| Error red | `#fb2c36` | `#ff8f8f` |
| Warning orange | `#f97316` | `#fb9550` |

- Translucent panels (dock cards, code blocks) follow the new surface color.

- Text, including muted and faint, meets 4.5:1 on each surface it appears on, hover included.
- White text on the primary gradient gets a slightly deeper end color to reach 4.5:1. Icons on a solid accent use the accent's own foreground color, which is still white in light mode.
- The user's chat bubble casts a dark shadow instead of an accent-colored glow, which looked too bright.
- The terminal keeps the `uniDark` ANSI colors on the new surface color, so it blends with the app. ANSI 0 (black) and 8 (bright black, used for dim text) become `#38545c` and `#8fa9af`, because they would lose contrast on it. This is a copy in the harness; the shared preset is unchanged.
- The Electron window's first-paint color follows the new canvas, for main and detached windows. It follows the OS only, as today, so a Settings choice that differs from the OS can still flash. That is outside this change.
- The dark values are written once, through a Tailwind variant that covers both cases (dark from the OS and dark picked in Settings), so the two cannot drift apart.

## Alternatives and Why Not?

- **Change the shared uni-ui dark palette.** Every app that uses uni-ui, the gallery, the docs, and the goldens on two platforms would change, and the request was about the harness. If the user likes the result, moving it into uni-ui is a small follow-up.
- **Neutral gray surfaces.** Lighter, but no longer the teal Uni theme.
- **Only lighten the text.** Fixes contrast, but the app would still look nearly black.
