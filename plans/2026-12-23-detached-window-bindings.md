# Bind uni-dom helpers to the window that owns the node

## Goals

- `Portal`, `ClickOutside`, and the resize and intersection bindings work in a Dock panel detached into its own window, as they do in the main window.
- `Keyboard.bind` shortcuts and `Focus.active` also cover detached windows, and leave no listeners when a window closes.

## Background

- #974 left these out because bindings attach before their node is mounted, so the node still belonged to the main document.
- The Dock renders a detached panel's content anew inside the window; it never moves existing nodes. So a parent's document is always known when a child is created.

## Design

Lane: Standard direction, pre-approved by the goal run.

- The renderer gives each new element its parent's document at creation. Bindings can then read the right window from their node, with no registry of moved nodes.
- Elements are created by the page and then adopted, not created by the other document, so an app's `case e: dom.HTMLElement` keeps matching.
- All portals without an explicit target follow their node, `Portal.toBody` included: a `Dialog` declared in a detached panel opens in that panel's window and blocks only that window. Dialogs declared in the page stay in the page.
- uni-ui's private list of open windows moves to uni-dom, so `Keyboard` and `Focus` listen on each window while it is open.
- Closing a window clears the pressed keys, because their keyup never arrives.

## Alternatives and Why Not?

- **Create elements with the other window's document.** They get that window's classes, and type checks in app code fail.
- **Rebind on a "node moved" notification.** Needed only if live nodes moved between windows; they don't.
