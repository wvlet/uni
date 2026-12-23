# Detect the delimiter of CSV input

## Goals

- An app that takes CSV files from its users can read them without asking which delimiter they use.

## Background

- Spreadsheets write `;` in countries with a decimal comma, and exports often use a tab or `|`.

## Design

- Lane: Standard, pre-approved.
- `CSV.withDetectedDelimiter(sample)` returns the format with the delimiter that fits. The sample is a text or the start of a file.
- The delimiter is the one that splits the most records into as many fields as the first record. The real parser counts the fields, so quotes and line breaks inside fields work.
- When two fit equally well, the comma loses, because it is the most common one inside values.
- When none fits, the format keeps its delimiter.
- It is never automatic: a guess can be wrong, so the caller asks for it.

## Alternatives and Why Not?

- Count characters per line: quoted fields and decimal commas mislead it.
- Detect quotes, header, and types too: no one has asked for them, and each adds a way to be wrong.
