# Component chips for a gallery story that is a class

## Goals

- The minimal app on the gallery's Get started page shows component chips, and pointing at one marks its part of the preview and its line of code, as in every other story.

## Background

- The chips come from a macro that reads a story's code. It could only see an `inline def`.
- The minimal app has to stay a plain class, so readers can copy it as it is.

## Design

Lane: Express, a change to the example gallery only.

- `Story.of` is for a story that is a class. The macro reads the class's code to list its components, which needs the compiler option `-Yretain-trees` in the gallery's build.
- The macro can't change the class, so the preview's parts are marked when the story mounts, by their `data-slot` names in order. A kind with another number of parts than lines of code stays unmarked.
