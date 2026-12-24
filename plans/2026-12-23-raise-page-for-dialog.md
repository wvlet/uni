# Raise the page when a detached window's shortcut opens its dialog

## Goals

- A dialog or command palette of the page that opens from a detached Dock window is visible to the user, not hidden behind that window.

## Background

- Global `Keyboard.bind` shortcuts also fire in detached windows, while a palette in the app root opens in the page.
- Chromium ignores `window.focus()` from the page itself, so the call `UiAgent` made before a confirmation did nothing.

## Design

Lane: Express. The user approved this option for the goal run.

- When a modal overlay opens in the page while a detached window has focus, bring the page to the front, then focus the overlay.
- When the overlay closes, bring the detached window back, unless something else in the page took the focus. The browser refuses after a bare Escape, which it doesn't count as user activity.
- The detached window opens the page by its window name, which browsers allow shortly after a key press or click there.
- An overlay rendered in the detached window, and any non-modal one, leaves the windows as they are.

## Alternatives and Why Not?

- **Render the overlay in the focused window.** Its portal target is chosen when it renders, so this needs a larger change to every overlay.
