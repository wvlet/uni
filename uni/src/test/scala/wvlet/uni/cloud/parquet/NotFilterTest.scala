package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.test.UniTest

import java.io.ByteArrayOutputStream
import java.time.LocalDate
import scala.util.Random

/** Negated filters and `isIn` over any literals, checked against a three-valued evaluator */
class NotFilterTest extends UniTest:
  FileSystemInit.init()

  private type Row = Map[String, Any]

  private val schema = ParquetSchema
    .builder()
    .required("id", ParquetType.INT32)
    .optional("i", ParquetType.INT64)
    .optional("d", ParquetType.DOUBLE)
    .optional("s", ParquetType.STRING)
    .optional("day", ParquetType.DATE)
    .optional("dec", ParquetType.decimal(20, 2))
    .build()

  private val day0 = LocalDate.of(2026, 1, 1)

  private val rows: IndexedSeq[Row] =
    val rnd                      = Random(11)
    def opt(i: Int, v: Any): Any =
      // Row groups of one value, of nulls only, and mixed ones
      if i / 100 % 5 == 1 || (i / 100 % 5 != 2 && rnd.nextInt(5) == 0) then
        null
      else
        v
    (0 until 1500).map { i =>
      val k = i / 100 % 6
      Map(
        "id" -> i,
        "i"  -> opt(i, k.toLong),
        "d"  ->
          opt(
            i,
            if rnd.nextInt(6) == 0 then
              Double.NaN
            else
              k.toDouble
          ),
        "s"   -> opt(i, s"s${k}"),
        "day" -> opt(i, day0.plusDays(k)),
        "dec" -> opt(i, BigDecimal(k * 25, 2))
      )
    }

  private lazy val file: ParquetFile =
    val out = ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(
      out,
      schema,
      ParquetWriteOptions.default.withRowGroupSize(1024).withPageSize(512)
    )
    try rows.foreach(w.write(_))
    finally w.close()
    Parquet.open(out.toByteArray)

  override protected def afterAll: Unit = file.close()

  /** SQL's three-valued answer: None is unknown */
  private def eval(f: ParquetFilter, row: Row): Option[Boolean] =
    def compare(a: Any, op: Op, b: Any): Boolean =
      def by(c: Int): Boolean =
        op match
          case Op.Eq =>
            c == 0
          case Op.Lt =>
            c < 0
          case Op.LtEq =>
            c <= 0
          case Op.Gt =>
            c > 0
          case Op.GtEq =>
            c >= 0
      (a, b) match
        case (x: Double, _) if x.isNaN =>
          false
        case (x: Double, y: Double) =>
          by(x.compare(y))
        case (x: Long, y: Long) =>
          by(x.compare(y))
        case (x: String, y: String) =>
          by(x.compareTo(y))
        case (x: LocalDate, y: LocalDate) =>
          by(x.compareTo(y))
        case (x: BigDecimal, y: BigDecimal) =>
          by(x.compare(y))
        case _ =>
          fail(s"${a} vs ${b}")
    f match
      case Compare(c, op, v) =>
        Option(row(c)).map(compare(_, op, v))
      case OneOf(c, vs) =>
        Option(row(c)).map(x => vs.exists(compare(x, Op.Eq, _)))
      case In(c, set) =>
        Option(row(c)).map(x => set.contains(x.asInstanceOf[Long]))
      case IsNull(c) =>
        Some(row(c) == null)
      case IsNotNull(c) =>
        Some(row(c) != null)
      case Not(x) =>
        eval(x, row).map(!_)
      case And(a, b) =>
        (eval(a, row), eval(b, row)) match
          case (Some(false), _) | (_, Some(false)) =>
            Some(false)
          case (Some(true), Some(true)) =>
            Some(true)
          case _ =>
            None
      case Or(a, b) =>
        (eval(a, row), eval(b, row)) match
          case (Some(true), _) | (_, Some(true)) =>
            Some(true)
          case (Some(false), Some(false)) =>
            Some(false)
          case _ =>
            None

  end eval

  private def expected(f: ParquetFilter): Seq[Any] = rows
    .filter(eval(f, _).contains(true))
    .map(_("id"))

  private def ids(f: ParquetFilter): Seq[Any] =
    file.readRows(ParquetReadOptions.default.withFilter(f)).map(_("id")).toSeq

  private def check(f: ParquetFilter): Unit =
    val want = expected(f)
    (f, ids(f)) shouldBe (f, want)
    // Row-group skipping never loses a matching row
    val kept = file.readRows(ParquetReadOptions.default.withRowGroupFilter(f)).map(_("id")).toSet
    (f, want.filterNot(kept.contains)) shouldBe (f, Seq.empty)

  private def groups(f: ParquetFilter): Int =
    file.selectRowGroups(ParquetReadOptions.default.withRowGroupFilter(f)).size

  private def literal(c: String, k: Int): Any =
    c match
      case "i" =>
        k.toLong
      case "d" =>
        k.toDouble
      case "s" =>
        s"s${k}"
      case "day" =>
        day0.plusDays(k)
      case "dec" =>
        BigDecimal(k * 25, 2)

  private val columns = Seq("i", "d", "s", "day", "dec")

  test("negate every comparison of every type") {
    for
      c  <- columns
      op <- Op.values
      k  <- Seq(-1, 0, 3, 5, 6)
    do
      check(!Compare(c, op, literal(c, k)))
  }

  test("drop nulls from a negated comparison, and keep NaN") {
    ids(!(col("i") === 3L)) shouldBe rows.filter(r => r("i") != null && r("i") != 3L).map(_("id"))
    val nan = rows
      .filter {
        _("d") match
          case x: Double =>
            x.isNaN
          case _ =>
            false
      }
      .map(_("id"))
    nan.isEmpty shouldBe false
    ids(!(col("d") < 100.0)) shouldBe nan
    ids(!(col("d") === 100.0) && !(col("d") >= 0.0)) shouldBe nan
  }

  test("test membership in lists of any literals") {
    for c <- columns do
      for ks <- Seq(Seq(3), Seq(0, 4), Seq(0, 1, 2, 3, 4, 5), Seq(-1, 9)) do
        check(col(c).isIn(ks.map(literal(c, _))))
        check(!col(c).isIn(ks.map(literal(c, _))))
      check(col(c).isIn(Seq.empty[Any]))
      check(!col(c).isIn(Seq.empty[Any]))
    check(!col("i").isIn(1L, 3L))
    ids(col("s").isIn("s1", "s3")) shouldBe ids(col("s") === "s1" || col("s") === "s3")
    // Integer literals of other types convert as they do for ===
    ids(col("i").isIn(Seq[Any](1, "3"))) shouldBe ids(col("i").isIn(1L, 3L))
    // A long list doesn't overflow the stack
    ids(col("s").isIn((0 until 20000).map(i => s"x${i}") :+ "s2")) shouldBe ids(col("s") === "s2")
  }

  test("combine a long negated list with other conjuncts") {
    val long = !col("s").isIn((0 until 20000).map(i => s"x${i}") :+ "s2")
    val want = ids(!(col("s") === "s2") && col("id") > 5 && col("i") < 4L)
    want.isEmpty shouldBe false
    ids(long && col("id") > 5 && col("i") < 4L) shouldBe want
  }

  test("evaluate random filters as three-valued logic does") {
    val rnd                            = Random(5)
    def gen(depth: Int): ParquetFilter =
      val c = columns(rnd.nextInt(columns.size))
      rnd.nextInt(
        if depth == 0 then
          4
        else
          8
      ) match
        case 0 =>
          IsNull(c)
        case 1 =>
          IsNotNull(c)
        case 2 =>
          Compare(c, Op.values(rnd.nextInt(5)), literal(c, rnd.nextInt(7)))
        case 3 =>
          OneOf(c, Seq.fill(rnd.nextInt(3))(literal(c, rnd.nextInt(7))))
        case 4 | 5 =>
          Not(gen(depth - 1))
        case 6 =>
          And(gen(depth - 1), gen(depth - 1))
        case _ =>
          Or(gen(depth - 1), gen(depth - 1))
    (0 until 200).foreach(_ => check(gen(4)))
  }

  test("skip row groups that a negated filter can't match") {
    val total = file.numRowGroups
    (total > 6) shouldBe true
    (groups(!(col("i") >= 1L)) < total) shouldBe true
    (groups(!(col("id") < 1400)) < total) shouldBe true
    groups(!(col("id") >= 0)) shouldBe 0
    groups(!col("id").isNotNull) shouldBe 0

    // One value in every row
    val out = ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, schema)
    try w.writeAll(Seq.fill(10)(rows(250) + ("id" -> 7) + ("d" -> 2.0)))
    finally w.close()
    val one = Parquet.open(out.toByteArray)
    try
      def skips(f: ParquetFilter): Boolean =
        one.selectRowGroups(ParquetReadOptions.default.withRowGroupFilter(f)).isEmpty
      skips(!(col("id") === 7)) shouldBe true
      skips(!col("id").isIn(5L, 7L)) shouldBe true
      skips(!col("s").isIn("s2", "s4")) shouldBe true
      skips(!(col("id") === 8)) shouldBe false
      skips(!col("id").isIn(5L, 8L)) shouldBe false
      // The statistics of a floating-point column can't rule NaN out
      skips(!(col("d") === 2.0)) shouldBe false
    finally
      one.close()
  }

  test("reject a null literal and a literal of the wrong type") {
    for bad <- Seq(col("i").isIn(Seq(1L, null)), !(col("i") === null), !col("day").isIn("nope")) do
      intercept[IllegalArgumentException](ids(bad))
  }

  test("negate filters on partition columns") {
    if FileSystem.isBrowser then
      skip("Dataset writers use local directories, which browsers don't have")
    val root = FileSystem.createTempDirectory("uni-parquet-not-filter")
    try
      val w = Parquet.newDatasetRecordWriter(
        root.path,
        ParquetSchema
          .builder()
          .required("id", ParquetType.INT32)
          .optional("p", ParquetType.INT32)
          .optional("c", ParquetType.STRING)
          .build(),
        ParquetDatasetWriteOptions.default.withPartitionBy("p", "c")
      )
      try
        w.write(Seq(0, 1, "JP"))
        w.write(Seq(1, 2, "US"))
        w.write(Seq(2, null, "JP"))
        w.write(Seq(3, 3, null))
      finally
        w.close()
      val ds = Parquet.dataset(root.path)
      try
        def read(f: ParquetFilter): (Int, Set[Any]) =
          val o = ParquetReadOptions.default.withFilter(f)
          (ds.selectFiles(o).size, ds.readRows(o).map(_("id")).toSet)
        read(!(col("p") === 1)) shouldBe (2, Set(1, 3))
        read(!(col("p") < 3)) shouldBe (1, Set(3))
        read(!col("p").isIn(1L, 2L)) shouldBe (1, Set(3))
        read(!col("c").isIn("JP")) shouldBe (1, Set(1))
        read(col("c").isIn("JP", "US")) shouldBe (3, Set(0, 1, 2))
        read(!(col("p") === 1 && col("c") === "JP")) shouldBe (2, Set(1, 3))
        // Unknown AND false is false, so the row with a null p matches
        read(!(col("p") === 1 && col("id") === 0)) shouldBe (4, Set(1, 2, 3))
        read(!col("p").isNotNull) shouldBe (1, Set(2))
      finally
        ds.close()
    finally
      FileSystem.deleteRecursively(root)
    end try
  }

end NotFilterTest
