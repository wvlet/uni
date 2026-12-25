# Chips for components that a gallery story keeps in a `val`

The Folding story keeps its `CodeEditor` in a `val`, because its buttons call `foldAll()` and `unfoldAll()` on it. `SourceTag` skipped every reference to a `val`, so the story had no `CodeEditor` chip, and the inspector didn't know the editor.

- The macro remembers each `val` of the story's code that holds a uni-ui component, and tags the component where the `val` is put into the page.
- The chip points at the line that creates the component, not at the line that uses the `val`.
- The `val` itself keeps its type, so the story can still call the component's methods.
- References to parameters, and to components built outside the story, stay without a chip.
