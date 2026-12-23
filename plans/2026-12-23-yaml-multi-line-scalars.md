# Color YAML scalars that span lines

## Goals

- Color a plain (unquoted) scalar over several lines as one string, not each line on its own.
- Color the text after a top-level `--- |` as a block scalar, even at column 0.

## Background

- The highlighter reads one line at a time. All it knows of the lines above is a small state.
- A block scalar already keeps the column of its key in that state.

## Design

Lane: Express, a fix with a clear diagnosis.

- A line that ends in a plain scalar leaves a `plain:<column>` state, like `block:<column>`.
- The next line goes on with the scalar if it is indented past that column. A comment, a sibling, a document marker, or a line with a key ends it.
- The owner of a scalar after `---` is at column -1, so its text can start at column 0.

## Known limitations

- The first line is colored before the next one is seen, so `a: 1` stays a number when text follows below it.
- A plain scalar inside an open `[` or `{` may still color each line on its own.
