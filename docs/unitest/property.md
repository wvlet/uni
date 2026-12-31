---
description: "Property-based testing in UniTest with forAll: generators, derived Arbitrary instances, shrinking, preconditions, and statistics, with no extra dependency."
---

# Property-Based Testing

An example-based test checks inputs you choose. A property-based test states a rule
that holds for every input, such as "reversing a list twice gives it back", and UniTest
generates the inputs to check it. New to the idea? Read the
[introduction in the Quick Start](./#_7-property-based-testing-check-a-rule) first.

Every `UniTest` has `forAll`, with no extra dependency. Call it with a body that
holds for every generated input. When the body fails, UniTest *shrinks* the input
to a minimal counter-example and reports the seed, so you can replay the run.

```scala
import wvlet.uni.test.UniTest

class ListLawsTest extends UniTest:
  test("addition is commutative") {
    forAll { (a: Int, b: Int) =>
      (a + b) shouldBe (b + a)
    }
  }

  test("reverse is an involution") {
    forAll { (xs: List[Int]) =>
      xs.reverse.reverse shouldBe xs
    }
  }
```

## Generators

Generators are in `wvlet.uni.test.check.Gen`. A `forAll` body receives values from
the type's `Arbitrary` instance, or from a `Gen` that you pass.

```scala test
import wvlet.uni.test.check.Gen

test("positive integers") {
  forAll(Gen.posNum[Int]) { n =>
    (n > 0) shouldBe true
  }
}

test("bounded integers") {
  forAll(Gen.chooseNum(1, 100)) { n =>
    (n >= 1 && n <= 100) shouldBe true
  }
}
```

Common combinators:

| Factory | Produces |
|---------|----------|
| `Gen.const(x)` | Always `x` |
| `Gen.chooseNum[T](min, max)` | Uniform number in `[min, max]` |
| `Gen.posNum[T]` | Positive, non-zero value |
| `Gen.oneOf(a, b, c)` | Uniform choice from values |
| `Gen.oneOfGen(g1, g2)` | Uniform choice from generators |
| `Gen.frequency(w1 -> g1, w2 -> g2)` | Weighted choice from generators |
| `Gen.listOf(g)` / `Gen.nonEmptyListOf(g)` | List of `g`, size-aware |
| `Gen.listOfN(n, g)` | List of exactly `n` elements |
| `Gen.setOf(g)` / `Gen.mapOf(gK, gV)` | Set / Map, size-aware |
| `Gen.option(g)` | `Some(g)` or `None` |
| `Gen.alphaChar` / `.numChar` / `.alphaNumChar` / `.asciiChar` | Single character |
| `Gen.alphaStr` / `.numStr` / `.alphaNumStr` / `.asciiStr` | Size-aware string |
| `Gen.identifier` | `[A-Za-z][A-Za-z0-9]*` |
| `Gen.sized(n => g)` / `Gen.resize(n, g)` | Read or override the current size |
| `Gen.recursive(leaf)(child => branch)` | Finite trees and ASTs (see below) |
| `Gen.lzy(g)` | Defers `g`, for generators that refer to each other |

Combine generators with `g.map`, `g.flatMap`, `g.filter`, `g.zip`, and
for-comprehensions:

```scala
val evenPositive: Gen[Int] = Gen.posNum[Int].map(_ * 2)

val labeledInt: Gen[(String, Int)] =
  for
    label <- Gen.alphaStr
    value <- Gen.chooseNum(0, 100)
  yield (label, value)
```

For recursive data such as trees, use `Gen.recursive`. It takes a leaf generator
and builds a branch from a generator of its children:

```scala
enum Expr:
  case Num(v: Int)
  case Neg(e: Expr)
  case Add(args: List[Expr])

val expr: Gen[Expr] = Gen.recursive(Gen.chooseNum(0, 9).map(Expr.Num(_))) { child =>
  Gen.oneOfGen(child.map(Expr.Neg(_)), Gen.listOf(child).map(Expr.Add(_)))
}
```

A value has at most `size` branch nodes and is at most `maxDepth` (default 8)
branches deep. With [`fuzzGen`](./fuzzing#typed-values-with-fuzzgen), a failing
tree reduces toward leaves.

## Arbitrary and derivation

`forAll` without a generator uses the given `Arbitrary[T]`. UniTest provides
instances for primitives, `String`, `Array[Byte]`, `List`, `Vector`, `Option`,
and small tuples. For your own types, use `derives`:

```scala test
import wvlet.uni.test.check.Arbitrary

case class Point(x: Int, y: Int) derives Arbitrary

sealed trait Shape derives Arbitrary
case class Circle(r: Int)                   extends Shape
case class Rect(w: Int, h: Int)             extends Shape
case class Triangle(a: Int, b: Int, c: Int) extends Shape

test("shapes round-trip through the renderer") {
  forAll { (s: Shape) =>
    Renderer.parse(Renderer.show(s)) shouldBe s
  }
}
```

`derives Arbitrary` on a sealed trait covers each case class. Fields of your own
types work when they have an `Arbitrary` given or a `Mirror`.

To get the generator of a type, use `Arbitrary.arbitrary[T]`:

```scala
forAll(Arbitrary.arbitrary[String]) { s =>
  s.length >= 0 shouldBe true
}
```

## Shrinking

When a property fails, UniTest shrinks the counter-example to a minimal value.
UniTest provides shrinkers for numeric primitives, `Boolean`, `Char`, `String`,
`Array[Byte]`, `List`, `Option`, and tuples up to arity 5. UniTest shrinks only inputs from
`Arbitrary`, as in `forAll { (x: A) => ... }`. With a generator, as in `forAll(gen)`,
UniTest reports the failing input as generated, because the generator might not
produce a simpler value.

```scala test
test("sum is never negative for non-negative inputs") {
  forAll { (xs: List[Int]) =>
    // Sum as Long: an Int sum of large inputs overflows
    xs.filter(_ >= 0).map(_.toLong).sum >= 0 shouldBe true
  }
}
```

If this property failed, the error message would show a list of one or two
elements instead of the random input.

Your own types get an empty shrinker by default. To shrink them, provide a given:

```scala
import wvlet.uni.test.check.Shrink

given Shrink[Point] = Shrink { p =>
  LazyList(Point(0, 0), Point(p.x, 0), Point(0, p.y))
}
```

## Preconditions with `==>` or `implies`

Use `==>`, or its alias `implies`, to discard samples that don't meet a
precondition. UniTest draws a new sample instead, and fails the test only when
it discards more than 500 samples.

Calling `skip`, `pending`, `cancel`, or `ignore` in the body ends the whole test with
that status, and so does a failure inside a `flaky` block.

```scala test
test("division by non-zero is self-inverse") {
  forAll { (a: Int, b: Int) =>
    (b != 0) ==> {
      // Multiply as Long: a * b can overflow Int
      ((a.toLong * b) / b) shouldBe a.toLong
    }
  }
}

test("reads the same way in prose") {
  forAll { (xs: List[Int]) =>
    xs.nonEmpty implies {
      xs.head shouldBe xs(0)
    }
  }
}
```

## Statistics: `classify` and `collect`

Use `classify` and `collect` to see which cases the generator produces. UniTest
prints the counts after the run.

```scala test
test("partition respects predicate") {
  forAll(Gen.listOf(Gen.chooseNum(-100, 100))) { xs =>
    classify(xs.isEmpty, "empty")
    classify(xs.size > 50, "large")
    collect(s"size=${xs.size / 10 * 10}")
    val (neg, nonNeg) = xs.partition(_ < 0)
    (neg ++ nonNeg).sorted shouldBe xs.sorted
  }
}
```

Example output:

```text
[property] 33 × size=0, 16 × size=40, 14 × large, 13 × size=10, 12 × size=30, 11 × size=20, 6 × size=60, 5 × empty, 5 × size=50, 2 × size=70, 2 × size=90
```

## Configuration

Override `propertyConfig` on the test class to change the settings of every
`forAll` in that class. To change only the sample count, override
`minSuccessfulTests`.

```scala
import wvlet.uni.test.check.PropertyConfig

class HeavyPropertyTest extends UniTest:
  override protected def propertyConfig: PropertyConfig =
    PropertyConfig.default
      .withMinSuccessful(500)
      .withSize(0, 256)
      .withSeed(1_234L) // reproducible runs
```

| Setting | Method | Default |
|------|--------|---------|
| Samples | `withMinSuccessful(n)` | 100 |
| Discard limit | `withMaxDiscarded(n)` | 500 |
| Size range | `withSize(min, max)` | `0..100` |
| Shrink budget | `withMaxShrinks(n)` | 1000 |
| Seed | `withSeed(s)` | `System.nanoTime()` |

Every failure message includes the seed. To reproduce a failure, pass that
seed to `propertyConfig.withSeed(...)` and run the test again. UniTest draws
the same samples.
