# Keep the CodeEditor find bar and the browser's Undo and Redo items across a remount

## Goals

- A `CodeEditor` that moves to another window, as with its Dock panel, keeps its find bar: open state, search text, replacement, and options.
- The browser's Undo and Redo menu items work from the first focus after the move, not only after the next edit.

## Background

- A move mounts the editor again with a new text area. #1527 carries the undo steps, selection, and scroll position over in `SavedView`; the find bar was dropped, and the browser has no edit of the new text area to undo.
- Chromium enables Undo and Redo from one history per page, and sends the menu's event to the element that owns the top step, whichever element has focus.
- Measured in headless Chromium 161: a hidden insert and delete are two steps, so undoing one from another field leaves a stray space in the text. Replacing one character with itself is one step that changes nothing.

## Design

Lane: Express — a fix with a clear diagnosis. The direction is pre-approved in the work item, and nothing new becomes visible.

- The find bar's state joins `SavedView`, open or closed. It is restored without taking focus and without moving the selection.
- The searched part of find in selection returns only when the text is unchanged. Otherwise the bar searches the whole text.
- On the first focus after a remount with saved steps, the history gives the browser a step that changes nothing, unseen by the app, and only for a menu item that is disabled. Undo steps that other fields of the page still have are left alone.
- Until the editor's next edit, an undo or redo from another field that reaches this step does nothing, as when the page had nothing to undo.
- Per-key work is unchanged.

## Alternatives and Why Not?

- **Offer the steps at mount.** The browser's editing commands need focus, and a remount must not take it.
- **Offer them even when another field has steps.** It would drop that field's redo steps and put a step without effect before its undo.
