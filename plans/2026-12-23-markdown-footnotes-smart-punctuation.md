# Footnotes and smart punctuation in the Markdown parser

## Goal

Read `[^1]` footnotes as GitHub does, and offer curly quotes, dashes, and ellipses as an option.

## Design

- A footnote definition is a container block. It stays where it was written, so `toMarkdown` still
  returns the input byte for byte. `MarkdownDocument.footnotes` numbers the notes that the text
  refers to, and the HTML renderer writes them at the end.
- `[^x]` is a reference only when the document defines `x`. Links win over references.
- Footnotes are part of `gfm`, which is on by default.
- Smart punctuation is off by default. It runs after autolinks, so URLs keep `--`, and reads each
  text's source to keep escaped characters.
