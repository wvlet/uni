# Screenshot goldens for uni-ui overlays

## Goals

- Catch style changes in overlays, as the goldens already do for the other components.

## Design

Lane: Express, tests only.

- Goldens in both themes for the menu, popover, tooltip, combobox list, dialog, alert dialog, command palette, and toasts.
- Each shot is the whole window at a small size. An overlay is placed in the window, and its backdrop and shadow lie outside the component.
