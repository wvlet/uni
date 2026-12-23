/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.test.result

import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

case class Sale(id: Long, country: String, amount: Double)
case class Point(x: Int, y: Int)

class ResultCompareTest extends UniTest:

  private def same(
      a: Iterable[Any],
      e: Iterable[Any],
      c: ResultCompareConfig = ResultCompareConfig()
  ) = ResultCompare.same(a, e, c)

  test("bags match in any order with the same multiplicities") {
    Seq(3, 1, 2, 1) shouldBeInAnyOrder Seq(1, 1, 2, 3)
    same(Seq(1, 2), Seq(1, 2, 2)) shouldBe false
    same(Seq(1, 1, 2), Seq(1, 2, 2)) shouldBe false
    same(Seq.empty, Seq.empty) shouldBe true
  }

  test("case class rows match in any order") {
    val sales = Seq(Sale(1, "JP", 10.5), Sale(2, "US", 3.0), Sale(3, "JP", 0.1 + 0.2))
    sales.reverse shouldBeInAnyOrder
      Seq(Sale(1, "JP", 10.5), Sale(2, "US", 3.0), Sale(3, "JP", 0.3))
    same(Seq(Point(1, 2)), Seq(Point(2, 1))) shouldBe false
  }

  test("map rows match with numbers of other types") {
    val rows = Seq(Map("id" -> 2L, "name" -> "b"), Map("id" -> 1L, "name" -> null))
    rows shouldBeInAnyOrder
      Seq(Map("id" -> 1, "name" -> None), Map("id" -> BigDecimal(2), "name" -> "b"))
  }

  test("NULL equals NULL") {
    ResultCompare.valueEquals(null, null) shouldBe true
    ResultCompare.valueEquals(None, null) shouldBe true
    ResultCompare.valueEquals(Some(1), 1L) shouldBe true
    ResultCompare.valueEquals(null, 0) shouldBe false
    ResultCompare.valueEquals("", null) shouldBe false
    Seq(Seq(1, null), Seq(null, null)) shouldBeInAnyOrder Seq(Seq(null, null), Seq(1, None))
  }

  test("numbers compare by value across types") {
    ResultCompare.valueEquals(1, 1L) shouldBe true
    ResultCompare.valueEquals(1L, BigDecimal("1.00")) shouldBe true
    ResultCompare.valueEquals(BigInt(5), java.math.BigDecimal("5")) shouldBe true
    ResultCompare.valueEquals(1.5, BigDecimal("1.5")) shouldBe true
    // A Float compares through its decimal form. Scala.js has no separate Float at run time, so
    // 0.1f is the double 0.10000000149... there
    if !isScalaJS then
      ResultCompare.valueEquals(0.1f, 0.1) shouldBe true
    ResultCompare.valueEquals(1, 2L) shouldBe false
    ResultCompare.valueEquals(1, "1") shouldBe false
    ResultCompare.valueEquals(BigDecimal("0.1000000001"), BigDecimal("0.1")) shouldBe false
  }

  test("floating numbers compare within a tolerance") {
    val sum = (1 to 10).map(_ => 0.1).sum
    ResultCompare.valueEquals(sum, 1.0) shouldBe true
    ResultCompare.valueEquals(1.0, 1.0001) shouldBe false
    ResultCompare.valueEquals(1.0, 1.0001, ResultCompareConfig().withRelTolerance(1e-3)) shouldBe
      true
    ResultCompare.valueEquals(sum, 1.0, ResultCompareConfig().noFloatTolerance) shouldBe false
    ResultCompare.valueEquals(1e-13, 0.0) shouldBe true
    ResultCompare.valueEquals(-0.0, 0.0, ResultCompareConfig().noFloatTolerance) shouldBe true
  }

  test("NaN equals NaN, and infinities only themselves") {
    ResultCompare.valueEquals(Double.NaN, Double.NaN) shouldBe true
    ResultCompare.valueEquals(Float.NaN, Double.NaN) shouldBe true
    ResultCompare.valueEquals(Double.NaN, 0.0) shouldBe false
    ResultCompare.valueEquals(Double.PositiveInfinity, Double.PositiveInfinity) shouldBe true
    ResultCompare.valueEquals(Double.PositiveInfinity, Double.MaxValue) shouldBe false
    ResultCompare.valueEquals(Double.NegativeInfinity, Double.PositiveInfinity) shouldBe false
    Seq(Double.NaN, 1.0) shouldBeInAnyOrder Seq(1.0, Double.NaN)
  }

  test("rows that match only within tolerance pair up even when tolerance is not transitive") {
    // 1 - 1e-9 is close to both expected values and 1 + 1e-9 only to 1.0, so a greedy pairing
    // that gives 1.0 to 1 - 1e-9 leaves 1 + 1e-9 without a partner
    val a = Seq(Seq("x", 1.0 + 1e-9), Seq("x", 1.0 - 1e-9))
    val e = Seq(Seq("x", 1.0), Seq("x", 1.0 - 1.5e-9))
    val c = ResultCompareConfig().withRelTolerance(0).withAbsTolerance(1.2e-9)
    // 1+1e-9 matches only 1.0; 1-1e-9 matches both
    ResultCompare.same(a, e, c) shouldBe true
    ResultCompare.same(a.reverse, e, c) shouldBe true
  }

  test("large groups of nearly equal rows match without comparing every pair") {
    val n = 20000
    // Each row equals only a few neighbors. The first column can't tell rows apart
    val expected = (0 until n).map(i => (1.0, i * 1e-3))
    val actual   = expected.map((a, b) => (a + 1e-13, b + 1e-13)).reverse
    ResultCompare.diff(actual, expected) shouldBe None
    // Neither can a column of NaN, which sorts together but isn't equal to itself
    val withNaN = expected.map((_, b) => (Double.NaN, b))
    ResultCompare.diff(withNaN.map((a, b) => (a, b + 1e-13)).reverse, withNaN) shouldBe None
    // No row has a partner
    ResultCompare.diff(expected.map((a, b) => (a, b + 1e3)), expected).isDefined shouldBe true
    // All rows equal each other
    val same = Seq.fill(n)(1.0)
    ResultCompare.diff(same.map(_ + 1e-13), same) shouldBe None
    ResultCompare.diff(same.map(_ + 1e-13) :+ 2.0, same :+ 3.0).isDefined shouldBe true
  }

  test("a long chain of swaps doesn't overflow the stack") {
    // Row i equals the expected rows i and i + 1, and first gets i. The last row equals only 0, so
    // every other row has to move on by one
    val n        = 20000
    val config   = ResultCompareConfig().withAbsTolerance(1.0).withRelTolerance(0.0)
    val expected = (1.25 +: Seq.fill(n)(0.25)).zipWithIndex.map((x, i) => (i.toDouble, x))
    val actual   = (0 until n).map(i => (i + 0.5, 0.25)) :+ (0.9, 2.15)
    ResultCompare.diff(actual, expected, config) shouldBe None
  }

  test("matching agrees with a search over all pairings") {
    val config = ResultCompareConfig().withAbsTolerance(1.0).withRelTolerance(0.0)
    def close(a: (Double, Double), b: (Double, Double)) =
      math.abs(a._1 - b._1) <= 1.0 && math.abs(a._2 - b._2) <= 1.0
    val row = Gen.chooseNum(0, 3).zip(Gen.chooseNum(0, 3))
    forAll(Gen.listOfN(5, row.zip(row))) { rows =>
      // Never exactly equal, so that every row goes through the matching
      val actual   = rows.map((a, _) => (a._1 * 0.7, a._2 * 0.7))
      val expected = rows.map((_, e) => (e._1 * 0.7 + 0.01, e._2 * 0.7 + 0.01))
      val pairs    = expected.permutations.exists(p => actual.zip(p).forall(close))
      ResultCompare.diff(actual, expected, config).isEmpty shouldBe pairs
    }
  }

  test("nested values compare element-wise") {
    ResultCompare.valueEquals(Array(1, 2), Seq(1L, 2L)) shouldBe true
    ResultCompare.valueEquals(Seq(Seq(1.0)), List(Vector(1))) shouldBe true
    ResultCompare.valueEquals(Map("a" -> Seq(1)), Map("a" -> List(1L))) shouldBe true
    ResultCompare.valueEquals(Map("a" -> 1), Map("a" -> 1, "b" -> 2)) shouldBe false
    ResultCompare.valueEquals(Set(1, 2), Set(2L, 1L)) shouldBe true
    ResultCompare.valueEquals((1, "a"), (1L, "a")) shouldBe true
    ResultCompare.valueEquals(Seq(1, 2), Seq(2, 1)) shouldBe false
    Seq(Array[Byte](1, 2), Array[Byte](3)) shouldBeInAnyOrder Seq(Array[Byte](3), Array[Byte](1, 2))
  }

  test("big numbers compare exactly") {
    val digits = "1" * 35
    ResultCompare.valueEquals(BigInt(digits), java.math.BigDecimal(digits)) shouldBe true
    ResultCompare.valueEquals(BigInt(digits), BigInt(digits + "0") / 10 + 1) shouldBe false
    ResultCompare.valueEquals(BigDecimal("1e400"), Double.PositiveInfinity) shouldBe false
  }

  test("maps pair their entries one to one") {
    // Both entries of the first map are within tolerance of 1.0, but 5 has no partner
    ResultCompare.valueEquals(
      Map(1.0 -> "a", (1.0 + 1e-13) -> "a"),
      Map(1.0 -> "a", 5             -> "z")
    ) shouldBe false
    // Rows whose maps have numeric keys and a value only within tolerance still pair up
    Seq(Map(1 -> "a", 2 -> "b", "x" -> (0.1 + 0.2))) shouldBeInAnyOrder
      Seq(Map(2 -> "b", 1 -> "a", "x" -> 0.3))
  }

  test("a difference shows nested values") {
    ResultCompare.diff(Seq(Map("bin" -> Array[Byte](1, 2))), Seq.empty) shouldMatch {
      case Some(msg) if msg.contains("Map(\"bin\" -> Array(1, 2))") =>
    }
  }

  test("ordered results must match row by row") {
    val c = ResultCompareConfig().withOrdered
    same(Seq(1, 2, 3), Seq(1, 2, 3), c) shouldBe true
    ResultCompare.diff(Seq(1, 3, 2), Seq(1, 2, 3), c) shouldBe
      Some("Results differ at row 1: expected <2> but got <3>")
    ResultCompare.diff(Seq(1), Seq(1, 2), c) shouldBe
      Some("Expected 2 rows but got 1: missing row 1 <2>")
    ResultCompare.diff(Seq(1, 2), Seq(1), c) shouldBe
      Some("Expected 1 rows but got 2: unexpected row 1 <2>")
  }

  test("rows ordered by a key compare ties as a bag") {
    val c = ResultCompareConfig().withOrderedBy[Sale](_.country)
    val e = Seq(Sale(1, "JP", 1), Sale(2, "JP", 2), Sale(3, "US", 3))
    same(Seq(Sale(2, "JP", 2), Sale(1, "JP", 1), Sale(3, "US", 3)), e, c) shouldBe true
    same(Seq(Sale(3, "US", 3), Sale(1, "JP", 1), Sale(2, "JP", 2)), e, c) shouldBe false
    ResultCompare.diff(Seq(Sale(1, "JP", 1), Sale(3, "JP", 2), Sale(3, "US", 3)), e, c) shouldMatch {
      case Some(msg) if msg.startsWith("Rows with sort key <\"JP\">") =>
    }
    ResultCompare.diff(Seq(Sale(1, "JP", 1), Sale(3, "US", 3), Sale(2, "JP", 2)), e, c) shouldBe
      Some("Results are not in sort order: rows with sort key <\"JP\"> appear again in group 2")
    ResultCompare.diff(Seq(Sale(1, "JP", 1), Sale(2, "JP", 2)), e, c) shouldBe
      Some("Results differ: missing rows with sort key <\"US\">")
  }

  test("sort keys within the value tolerance stay apart") {
    // 0.0 and 4.9E-324 are within the default tolerance, but are two sort keys
    val c    = ResultCompareConfig().withOrderedBy[(Double, Int)](_._1)
    val rows = Seq((0.0, 25), (0.0, 55), (4.9e-324, 25))
    same(rows, rows, c) shouldBe true
    same(Seq((0.0, 55), (0.0, 25), (4.9e-324, 25)), rows, c) shouldBe true
    ResultCompare.diff(Seq((0.0, 25), (4.9e-324, 25), (0.0, 55)), rows, c) shouldMatch {
      case Some(msg)
          if msg.startsWith("Results are not in sort order") && msg.endsWith("group 2") =>
    }
  }

  test("sort keys of the two results still compare within the tolerance") {
    val c = ResultCompareConfig().withOrderedBy[(Double, Int)](_._1)
    same(Seq((0.1 + 0.2, 1), (1.0, 2)), Seq((0.3, 1), (1.0, 2)), c) shouldBe true
    same(Seq((-0.0, 1), (1.0, 2)), Seq((0.0, 1), (1.0, 2)), c) shouldBe true
  }

  test("row count mode compares only sizes") {
    val c = ResultCompareConfig().withRowCountOnly
    same(Seq(1, 2), Seq(3, 4), c) shouldBe true
    ResultCompare.diff(Seq(1), Seq(3, 4), c) shouldBe Some("Expected 2 rows but got 1")
  }

  test("normalize maps values before comparison") {
    // An engine that returns dates as day counts, against one that returns strings
    val c = ResultCompareConfig().withNormalize {
      case d: Int if d > 10000 =>
        java.time.LocalDate.ofEpochDay(d.toLong).toString
      case other =>
        other
    }
    same(Seq(Seq(1, 19723)), Seq(Seq(1, "2024-01-01")), c) shouldBe true
    same(Seq(Seq(1, 19723)), Seq(Seq(1, "2024-01-01"))) shouldBe false
  }

  test("a difference lists missing and unexpected rows") {
    ResultCompare.diff(Seq(1, 2, 4), Seq(1, 2, 3, 3)) shouldBe
      Some("""Results differ: expected 4 rows but got 3, 2 missing and 1 unexpected
          |  missing (2):
          |    3
          |    3
          |  unexpected (1):
          |    4""".stripMargin)
    ResultCompare.diff(
      (1 to 5).map(i => s"r${i}"),
      Seq.empty,
      ResultCompareConfig().withMaxShownRows(2)
    ) shouldBe Some("""Results differ: expected 0 rows but got 5, 0 missing and 5 unexpected
          |  unexpected (5):
          |    "r1"
          |    "r2"
          |    ... 3 more""".stripMargin)
  }

  test("a mismatch is a ResultMismatch") {
    val e = intercept[ResultMismatch] {
      Seq(1) shouldBeInAnyOrder Seq(2)
    }
    e.getMessage shouldContain "1 missing and 1 unexpected"
  }

  test("a shuffled result always matches") {
    val rows = Gen.listOf(
      Gen.oneOfGen(
        Gen.chooseNum(-3, 3).map(i => Seq(i, i * 0.1)),
        Gen.const(Seq(null, Double.NaN)),
        Gen.alphaStr.map(s => Seq(s, s.length.toLong))
      )
    )
    fuzzGen("result-shuffle", rows.zip(Gen.chooseNum(0L, Long.MaxValue))).withIterations(300) {
      (rs, seed) =>
        val shuffled = scala
          .util
          .Random(seed)
          .shuffle(rs)
          .map(
            _.map {
              case i: Int =>
                i.toLong
              case d: Double =>
                d + d * 1e-12
              case other =>
                other
            }
          )
        shuffled shouldBeInAnyOrder rs
        if rs.nonEmpty then
          ResultCompare.same(shuffled.tail, rs) shouldBe false
    }
  }

end ResultCompareTest
