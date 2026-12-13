---
description: "Compare query results and datasets in UniTest with shouldBeInAnyOrder and ResultCompare: any row order, NULL equality, and float tolerance."
---

# Comparing Results

`shouldBeInAnyOrder` checks rows whose order is not fixed, such as a dataset
read across files or the rows of a query. It compares rows the way query results
compare:

- Rows match in any order, with the same number of copies.
- NULL (`null` or `None`) equals NULL.
- Numbers compare by value across types, so `1`, `1L`, and `BigDecimal(1)` are equal.
- A `Float` or `Double` matches within a small tolerance.
- Nested `Seq`, `Array`, `Map`, and case class values compare element by element.

```scala test
test("rows in any order") {
  val rows = Seq(Map("id" -> 2L, "name" -> "b"), Map("id" -> 1L, "name" -> null))
  rows shouldBeInAnyOrder Seq(Map("id" -> 1, "name" -> None), Map("id" -> 2, "name" -> "b"))
  Seq(0.1 + 0.2, 1.0) shouldBeInAnyOrder Seq(1.0, 0.3)
}
```

For other rules, use `ResultCompare` from `wvlet.uni.test.result` with a
`ResultCompareConfig`. `ResultCompare.diff` returns the missing and unexpected rows
as text. `assertSame` throws the difference as a `ResultMismatch`, so a
[fuzz target](./fuzzing) reduces a mismatch as one bug.

| Config | Description |
|--------|-------------|
| `withOrdered` | Rows must also come in the same order |
| `withOrderedBy(key)` | Rows must come in the order of `key`, as under ORDER BY. Rows with equal keys compare in any order |
| `withRowCountOnly` | Compare only the number of rows, for results that are not determined (LIMIT without a total order, sampling) |
| `withAbsTolerance(t)`, `withRelTolerance(t)`, `noFloatTolerance` | Tolerance for floating numbers (defaults: 1e-12 absolute, 1e-9 relative) |
| `withNormalize(f)` | Map every value, nested ones included, to a common form first, such as a day count to a date string |

```scala test
import wvlet.uni.test.result.{ResultCompare, ResultCompareConfig}

test("rows ordered by a key") {
  case class Sale(id: Long, country: String)
  val config = ResultCompareConfig().withOrderedBy[Sale](_.country)
  // The two JP rows are tied, so their order does not count
  ResultCompare.assertSame(
    Seq(Sale(2, "JP"), Sale(1, "JP"), Sale(3, "US")),
    Seq(Sale(1, "JP"), Sale(2, "JP"), Sale(3, "US")),
    config
  )
}
```

On Scala.js, a `Float` is a `Double` at run time. `0.1f` equals `0.1` only on the JVM
and Scala Native.
