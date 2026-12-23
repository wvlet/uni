# Keep the uni-harness layout per window

## Goals

- Folding the sidebar, moving a dock panel, or switching the theme in one window leaves the other windows as they are.

## Background

- The view and the dock's open state were already per window. The sidebar, theme, dock layout, and widths used `Storage.local`, which keeps all windows in step.

## Design

- Lane: Express. The goal run pre-approved the item, and it adds no setting.
- Every layout value now works like the view: a window keeps its own, and a new window starts from the last change made in any window.
- Each window's copy is in `sessionStorage`, so a reload keeps that window's layout instead of taking another's.
- The `localStorage` keys and values stay the same, so a saved layout carries over.

## Alternatives and Why Not?

- Keep the theme shared: simpler to explain, but the item asks for it per window, and a new window still follows the last choice.
