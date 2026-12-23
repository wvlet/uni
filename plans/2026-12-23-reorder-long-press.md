# Long-press drag for Reorder items without a grip

## Goals

- A touch user can reorder a list whose items have no grip, by holding an item and then dragging it.
- Swiping an item still scrolls, and a tap still clicks.

## Background

- A touch on an item without a grip never starts a drag today, since the touch may be a scroll (#931).
- Once the browser scrolls for a touch, it cancels the pointer. To stop it, a `touchmove` listener has to be on the element before the touch starts.
- Phones also open a menu or select text on a long press.

## Design

- Holding an item in place for 400 ms picks it up. It fades as in any drag, then follows the finger. Moving more than 10 px first, lifting the finger, or adding a second finger ends the wait.
- Lifting the finger without moving puts the item back, and doesn't click it.
- An item with its own context menu still opens it on a long press, and the pickup ends. The browser's own menu stays closed.
- An item with a grip keeps dragging only from the grip.
- `PointerDrag` gets the option (`hold`), so other drags can use it. `Reorder` turns it on for touches, so `VirtualList` and `DataTable` rows get it too.
- Text in items without a grip can't be selected on a touch screen while reordering is on.

## Alternatives and Why Not?

- `touch-action: none` on the items: the list could no longer be scrolled by touch.
