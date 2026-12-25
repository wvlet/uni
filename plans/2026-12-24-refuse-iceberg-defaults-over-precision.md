# Refuse Iceberg decimal defaults that don't fit their column

## Goals

- A decimal `initial-default` beyond its column's precision fails with a clear error, at once.
- Table metadata can no longer hold a thread by naming a default such as `1e10000000`.

## Background

- Files written before a column was added read as the column's `initial-default`. Uni parses it when it opens the table, and sets its scale without checking the precision.
- Setting the scale of `1e10000000` writes out its zeros: about 1 s on the JVM and minutes on Node.js. The table then opens, and reads return a value the column can't hold.
- `1e-10000000` costs the same on the JVM before it is refused.
- DECIMAL column writes had this cost, and compare the number of integer digits first since PR 1553.
- Uni doesn't read `write-default`.

## Design

Lane: Express. The user approved the refusal on 2026-12-24.

- The check of DECIMAL column writes is shared, so both places agree on what fits.
- Only a read that needs the default fails: one that selects the column, from a file that lacks it. Such tables open today, so their other columns and files stay readable.
- The error names the column, the value (cut when long), and the type.
- A default with more decimals than the column's scale is still refused when the table opens, now without the cost.
- Decoding stays unlimited for exponents.

## Alternatives and Why Not?

- **Refuse when the table opens.** Simpler, and what other unreadable defaults do, but tables that read correctly today would stop opening.
