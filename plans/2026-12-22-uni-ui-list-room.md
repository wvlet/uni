# Shrink uni-ui Select and Menu lists to the room beside their trigger

## Goals

- A long `Select`, `Menu`, or `ContextMenu` list stays fully inside the window while its trigger is in view. Today its end can be off-screen, and because the list is `position: fixed`, scrolling the page doesn't reveal it.
- The chosen option and the highlighted item stay in view in the shorter list.

## Background

- Reproduced on main with a 60-item list and a trigger halfway down the test window: `Select` and `Menu` lists both leave the window.
- The lists are capped at `min(360px, window height - 16px)`, which ignores where the trigger is. A list that fits on neither side goes to the roomier side and sticks out.
- #1369 fixed this for `Combobox`: `Anchored.applyTo` publishes the room beside the anchor as `--uni-overlay-room`, and the popup's CSS uses it as a height limit.
- For an overlay placed left or right of its anchor, that variable holds a width. uni-ui has no submenus, but `Menu.withSide(Side.Right)` is public.
- `Combobox` keeps focus in its field, while `Select` and `Menu` move focus into the list.

## Design

Lane: UI — a visual bug fix on existing components, with no new API, setting, or state. #1369 must merge first.

- User flow: the user opens a long list near the middle of a short window. The list is as tall as the room on its side, scrolls inside, and shows the chosen option, or the first item (the last one when ArrowUp opens a menu). Nothing changes when the list already fits. Escape closes it as before.
- `Select`, `Menu`, `ContextMenu`, and `Combobox` share one height rule based on `--uni-overlay-room`, and the Combobox copy goes away. `CodeCompletion` and `CodeHover` place themselves and don't change.
- `--uni-overlay-room` becomes the height available to the overlay on every side: the room above or below for Top and Bottom, and the window height minus margins for Left and Right. The variable is not released yet, so its meaning can still change.
- When an open list gets shorter, because the window or the trigger moved, the highlighted row stays in view if it was in view before. `Combobox` is not affected.
- Popovers and tooltips keep their size: their content is up to the app.
- Tests cover all three components, the sideways menu, and a list that gets shorter while open.

## Alternatives and Why Not?

- **A separate CSS rule for `data-side="left"` and `"right"`.** The overlay is measured before `data-side` is set, so the first placement would use the wrong height.
- **Let the list cover its trigger, as native menus do.** It keeps lists longer, but changes how every overlay is placed and differs from `Combobox`.
