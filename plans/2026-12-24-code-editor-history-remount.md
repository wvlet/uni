# Keep CodeEditor undo steps when the editor is mounted again

## Goals

- Detaching a Dock panel, or bringing it back, keeps the undo and redo steps, the selection, and the scroll position of its `CodeEditor`.

## Background

- The move unmounts the editor and mounts the same instance with a new text area. The setup made an empty history each time.
- Steps are ranges in the text, so they are valid only for the exact text the history last saw.

## Design

- Lane: Express, approved with the goal run. No new public API.
- On unmount, the editor instance keeps the steps with their text, the selection, and the line at the top of the view.
- The next mount continues with them when its text is the same. Otherwise everything starts over, as after an app write.
- The top line is kept, not the pixel offset, because word wrap can differ in the new window.

## Alternatives and Why Not?

- Moving the text area element itself: the renderer builds a new element in the other document, for every component.
