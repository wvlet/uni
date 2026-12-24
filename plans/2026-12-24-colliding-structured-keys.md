# Colliding keys of options, tuples, list maps, and case classes

## Problem

- Decoded maps and sets of options, tuples, or case classes take quadratic time when many keys share a hash code.
- The `ListMap` weaver takes quadratic time for every map, colliding or not.
- A `BigDecimal` with very many digits is slow to compare with each of many short ones that share its hash code.

## Design

- `KeyOrdering` covers options, eithers, tuples, `LocalDate`, `LocalTime`, and `Duration`. Their equality is fixed, so a tree can hold them.
- A case class can define its own `equals`, so it stays in a hash map. The input is refused when such keys need more than 32 million comparisons, which is about 8,000 different keys with one hash code.
- `BigDecimal` numbers with one hash code, also inside other keys, are refused when their number times the difference in their digits passes the same limit. Differences up to 1,000 digits, which cover all doubles, are always fine.
- Keys are compared part by part, so one very long key does not slow down the others.
- `CollisionSafeMap.listMap` finds repeated keys with a hash map or tree, then builds the `ListMap` from distinct entries.

## Left out

- A `ListMap` with case class keys. Such a class may define `==` without a matching hash code, and only comparing every pair keeps its meaning.
