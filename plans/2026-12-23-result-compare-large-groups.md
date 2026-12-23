# Compare large results of nearly equal rows quickly

## Goals

- `ResultCompare` handles results of tens of thousands of rows whose floating numbers differ slightly.

## Background

- Rows that aren't exactly equal are paired within groups of the same shape. Every pair in a group was compared, so 20,000 rows took 400 million comparisons.
- The pairing recursed along each chain of swaps, which can overflow the stack on Scala.js and Native.

## Design

- Lane: Express, an internal change with the same results.
- Sort each group by the number that leaves the fewest candidates. A row then meets only the rows within the tolerance of that number.
- Pair each row with its first free candidate, then search for chains of swaps with a queue instead of recursion.

## Alternatives and Why Not?

- Round the numbers and compare hashes: two numbers within the tolerance can round apart.
- Limit the group size: a large correct result would fail.
