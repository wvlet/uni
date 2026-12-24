# Color a multi-line outermost JSX tag

## Goals

- The attributes and text of a JSX tree's first tag color correctly when the tag spans lines.
- A multi-line template literal in such a tag no longer colors the rest of the file as a string.
- A wrong guess, such as `a <b`, still can't color the rest of the file.

## Background

- The tokenizer sees one line and a state, and guesses tags from what comes right before `<`.
- The state of an outermost tag was cut at every line end to contain wrong guesses. That cut also lost right guesses.

## Design

- Lane: Express, approved with the goal run. No API change.
- A tag at the start of a line, or after an operator, an opening bracket, a comma, or `return`, is a sure enough guess to span lines.
- A tag after a word on its line (`a <b`) still ends with the line.
- Any outermost tag also ends at a character that no tag can hold there, such as `;`, `(`, `,`, or `=>`. The character then colors as code.

## Alternatives and Why Not?

- Span lines only when the line holds just `<Name`: misses `<Button kind="a"` followed by more attributes.
- Look ahead to the closing `>`: a tokenizer sees one line at a time.
