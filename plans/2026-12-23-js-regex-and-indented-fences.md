# JavaScript regexes after conditions, and indented Markdown fences

## Goals

- Color the regular expression in `if (x) /re/.test(y)` as one.
- Tokenize the code in an indented Markdown fence as if the fence weren't indented.

## Background

- After `)`, a slash usually divides: `(a) / b`. Only the `)` that ends the condition of `if`, `while`, `for`, or `with` comes before a statement.
- After `]`, a slash always divides, so that half of the reported limitation is correct behavior.
- CommonMark removes the indentation of the opening fence from each code line.

## Design

Lane: Express, two fixes with a clear diagnosis.

- The JavaScript tokenizer tracks the parentheses of a condition in its line state, so a condition can span lines.
- The Markdown tokenizer keeps the fence's indentation in its line state, and drops up to that many spaces before the inner language sees a line.
