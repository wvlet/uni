# Fold code blocks in a read-only CodeEditor

## Goals

- People can close code blocks in a read-only `CodeEditor`, to get an overview of long generated code, configs, or query results.
- The app's text is never touched: folding is a way of looking at it.

## Background

- The editor is a plain `<textarea>` with colors drawn on a layer behind it. A textarea can't hide a line.
- Folding while editing is out of scope: typing, undo, and IME input would have to map back to the full text.
- The tokenizer already knows which brackets are inside strings and comments.

## Design

Lane: Standard, with the direction approved in the work item. The prototype is the gate.

User flow:

- An app turns folding on with `.withFolding()`. In read-only mode, each line that starts a block gets an arrow in the gutter.
- Clicking the arrow closes the block. Its first line stays, with a `⋯` badge at its end, and the line numbers skip the hidden lines. Clicking the arrow or the badge opens it again.
- With the keyboard: ⌥⌘[ and ⌥⌘] (Ctrl-Shift-[ and Ctrl-Shift-] elsewhere) close and open the block at the cursor. With Shift added (Alt elsewhere) they close and open all blocks.
- Apps can call `foldAll()` and `unfoldAll()`, for a button of their own.

Decisions:

- While a block is closed, the textarea holds the text without the hidden lines. The full text stays the source for everything else: positions, markers, hover, bracket matching, and find work in offsets of the full text and are mapped at the textarea.
- With nothing closed, the textarea holds the full text and there is no mapping, so an editor that doesn't fold does no extra work.
- Copying a selection across a closed block copies the hidden lines too.
- Find counts hidden matches. Typing a query opens nothing, since its first letters match all over. Stepping to a hidden match, `revealLine`, and F8 open the blocks around the target.
- A block is what a bracket pair encloses, or the lines indented deeper than a line. One arrow per line, for the longer of the two. The line of the closing bracket stays visible. A multi-line string never ends the block around it.
- When the editor becomes editable, every block opens before the first key can arrive, and the arrows disappear.
- When the app changes the text above, below, or inside a closed block, the block stays closed and moves with its first line. A change that spans its first line, such as another file, opens it.
- Folding is off by default, because the arrows take space in the gutter of every existing read-only editor.

## Alternatives and Why Not?

- **Show the text in a plain element instead of a textarea when read-only.** Selection, keyboard movement, and screen reader support would need a second implementation, and long texts draw only the lines near the view, so the browser couldn't select across them.
- **Cover the hidden lines and shift the rest.** The textarea still lays them out, so the caret, selection, and scrollbar would be wrong.
- **On by default.** Changes the look of existing editors. An app can turn it on with one call.
