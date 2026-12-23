# Block comments with Mod-/ in CodeEditor

**Goals**
- Mod-/ works in HTML, XML, and CSS, which have no line comment.

**Design** (Express lane: one existing key, pre-approved)
- Mod-/ puts one block comment around the selected lines, from the first to the last non-blank character. Pressed again on any line of that comment, it removes the marks.
- Inside `<script>` and `<style>`, the embedded language's comments are used.
- Lines that mix code and comments don't change, because block comments don't nest.
- One undo step puts back the text and the selection.

**Alternatives and Why Not?**
- One comment per line: more marks to read, and tags or rules that span lines are harder to edit.
- Nesting anyway, as Monaco does: the first closing mark ends the comment and breaks the code.
