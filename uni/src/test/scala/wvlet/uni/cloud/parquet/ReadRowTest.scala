package wvlet.uni.cloud.parquet

import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import scala.collection.immutable.VectorMap

case class ReadRowSample(id: Long, s: Option[String], d: Double, tags: Seq[String]) derives Weaver

/** The comparison that other tests rely on must see each kind of difference */
class ReadRowTest extends UniTest:

  test("tell values apart") {
    val same = Seq[(Any, Any)](
      (null, null),
      (Double.NaN, Double.NaN),
      (Float.NaN, Float.NaN),
      (Array[Byte](1, 2), Array[Byte](1, 2)),
      (BigDecimal("1.0"), BigDecimal("1.0")),
      (Seq(Array[Byte](1), null), Seq(Array[Byte](1), null)),
      (VectorMap("a" -> Double.NaN), VectorMap("a" -> Double.NaN))
    )
    same.foreach((a, b) => ReadRow.sameValue(a, b) shouldBe true)
    val different = Seq[(Any, Any)](
      (null, 0),
      (0, null),
      ("", null),
      (0.0, -0.0),
      (1.5, Double.NaN),
      (Array[Byte](1, 2), Array[Byte](1, 3)),
      (Array[Byte](1), Array[Byte](1, 2)),
      (BigDecimal("1.0"), BigDecimal("1.00")),
      (Seq(1, 2), Seq(1)),
      (Seq(1, 2), Seq(2, 1)),
      (Seq(Seq(0.0)), Seq(Seq(-0.0))),
      (VectorMap("a" -> 1, "b" -> 2), VectorMap("b" -> 2, "a" -> 1)),
      (VectorMap("a" -> 1), VectorMap("a" -> null)),
      (VectorMap("a" -> 1), Seq("a" -> 1))
    )
    different.foreach((a, b) => ReadRow.sameValue(a, b) shouldBe false)
  }

  private val samples = (0 until 50).map(i =>
    ReadRowSample(i, Option.when(i % 3 != 0)(s"v${i % 4}"), i / 2.0, Seq.fill(i % 3)("t"))
  )

  private def read(
      rows: Seq[ReadRowSample],
      dictionary: Boolean = true,
      sizes: Boolean = true,
      columns: Seq[String] = Seq("id", "s", "d", "tags")
  ): IndexedSeq[ReadRow] =
    val f = Parquet.open(
      Parquet.writeBytes(rows, ParquetWriteOptions.default.withDictionaryEnabled(dictionary))
    )
    try ReadRow.all(f.readBatches(ParquetReadOptions.default.withColumns(columns*)), sizes)
    finally f.close()

  test("find the first row that differs") {
    val all = read(samples)
    all.size shouldBe 50
    ReadRow.firstDifference(all, read(samples)) shouldBe None
    ReadRow.firstDifference(IndexedSeq.empty, IndexedSeq.empty) shouldBe None
    ReadRow.firstDifference(all, all.take(49)) shouldBe Some(49)
    ReadRow.firstDifference(all.take(49), all) shouldBe Some(49)
    val changes = Seq[ReadRowSample => ReadRowSample](
      _.copy(id = -1),
      _.copy(s = None),
      _.copy(d = -1),
      _.copy(tags = Seq("u"))
    )
    changes.foreach { change =>
      ReadRow.firstDifference(all, read(samples.updated(7, change(samples(7))))) shouldBe Some(7)
    }
    // The names of the columns count, and so does whether a value comes from a dictionary
    ReadRow.firstDifference(
      read(samples, columns = Seq("id")),
      read(samples, columns = Seq("d"))
    ) shouldBe Some(0)
    // Row 0 has no string
    ReadRow.firstDifference(
      read(samples, columns = Seq("s")),
      read(samples, dictionary = false, columns = Seq("s"))
    ) shouldBe Some(1)
  }

  test("compare the sizes of dictionaries only when asked") {
    def rows(sizes: Boolean, last: String) = read(
      samples.take(6) :+ ReadRowSample(6, Some(last), 1, Nil),
      sizes = sizes,
      columns = Seq("s")
    ).take(6)
    ReadRow.firstDifference(rows(true, "v1"), rows(true, "new")) shouldBe Some(1)
    ReadRow.firstDifference(rows(false, "v1"), rows(false, "new")) shouldBe None
  }

  test("show a row") {
    read(samples, columns = Seq("id", "s"))(1).toString shouldBe
      """id={"v":1}#0/0,s={"v":"v1"}#0/4"""
  }

end ReadRowTest
