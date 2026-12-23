package wvlet.uni.cloud.arrow

import wvlet.uni.cloud.arrow.ArrowTestReader.*
import wvlet.uni.cloud.parquet.ColumnBatch
import wvlet.uni.cloud.parquet.ColumnVector
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetType
import wvlet.uni.test.UniTest

/** Fixed-width columns with nulls, written 64-byte aligned and read back slot for slot */
class ArrowFixedWidthTest extends UniTest:
  import ArrowType as T

  private def isNull(i: Int): Boolean = i % 7 == 3

  private def nulls(n: Int): Array[Boolean] = Array.tabulate(n)(isNull)

  private def ints(n: Int, lo: Int, hi: Int): Array[Int] =
    val span = hi.toLong - lo + 1
    Array.tabulate(n)(i => (lo + (i.toLong * 2654435761L % span + span) % span).toInt)

  private def longs(n: Int): Array[Long] = Array.tabulate(n)(i => (i - n / 2) * 0x9e3779b97f4a7L)

  private val opts = ArrowWriteOptions.default.withAlignment(64)

  /** The decoded value at every slot, null ones included: those keep the input value */
  private def checkColumn(c: Col, n: Int, expected: Int => Any): Unit =
    c.length shouldBe n
    c.nullCount shouldBe (0 until n).count(isNull)
    (0 until n).foreach { i =>
      c.isNull(i) shouldBe isNull(i)
      if c.values(i) != expected(i) then
        fail(s"${c.field.name} row ${i}: ${c.values(i)} != ${expected(i)}")
    }

  private def checkAligned(r: Result): Unit =
    val starts = r.batches.flatMap(_.bufferStarts)
    starts.nonEmpty shouldBe true
    starts.forall(_ % 64 == 0) shouldBe true

  for n <- Seq(1000, 13, 1) do
    test(s"write ${n} rows of each fixed-width type from an Arrow schema") {
      val fields = IndexedSeq(
        "i8"     -> T.Int(8, true),
        "u8"     -> T.Int(8, false),
        "i16"    -> T.Int(16, true),
        "i32"    -> T.Int(32, true),
        "i64"    -> T.Int(64, true),
        "f32"    -> T.FloatingPoint(32),
        "f64"    -> T.FloatingPoint(64),
        "day"    -> T.Date32,
        "ts"     -> T.Timestamp(ArrowTimeUnit.MICROSECOND, Some("UTC")),
        "dec32"  -> T.Decimal(9, 2, 32),
        "dec64"  -> T.Decimal(18, 2, 64),
        "dec128" -> T.Decimal(18, 2, 128),
        "dec256" -> T.Decimal(18, 0, 256),
        "s"      -> T.Utf8
      ).map((name, tpe) => ArrowField(name, tpe, nullable = true))
      val schema          = ArrowSchema(fields)
      val pq              = schema.toParquet
      def f(name: String) = pq.field(name).get
      val i8              = ints(n, -128, 127)
      val u8              = ints(n, 0, 255)
      val i16             = ints(n, -32768, 32767)
      val i32             = ints(n, Int.MinValue, Int.MaxValue)
      val i64             = longs(n)
      val f32             = Array.tabulate(n)(i => (i - 7) * 0.25f)
      val f64             = Array.tabulate(n)(i => (i - 7) * -1.5e300)
      val days            = ints(n, -100000, 100000)
      val dec32           = Array.tabulate(n)(i => ((i - n / 2) * 104729L) % 999999999L)
      val dec64           = longs(n).map(_ % 999999999999999999L)
      val strs            = Array.tabulate(n)(i => s"v${i}")
      val data            = strs.flatMap(_.getBytes("UTF-8"))
      val offsets         = strs.scanLeft(0)(_ + _.getBytes("UTF-8").length)
      val ns              = nulls(n)
      val batch           = ColumnBatch(
        n,
        IndexedSeq[ColumnVector](
          IntColumn(f("i8"), i8, ns),
          IntColumn(f("u8"), u8, ns),
          IntColumn(f("i16"), i16, ns),
          IntColumn(f("i32"), i32, ns),
          LongColumn(f("i64"), i64, ns),
          FloatColumn(f("f32"), f32, ns),
          DoubleColumn(f("f64"), f64, ns),
          IntColumn(f("day"), days, ns),
          LongColumn(f("ts"), i64, ns),
          LongColumn(f("dec32"), dec32, ns),
          LongColumn(f("dec64"), dec64, ns),
          LongColumn(f("dec128"), dec64, ns),
          LongColumn(f("dec256"), dec64, ns),
          BinaryColumn(f("s"), offsets, data, ns)
        )
      )
      val r = readStream(Arrow.toStreamBytes(schema, Seq(batch), opts))
      checkAligned(r)
      val b = r.batches.head
      checkColumn(b.column("i8"), n, i => BigInt(i8(i)))
      checkColumn(b.column("u8"), n, i => BigInt(u8(i)))
      checkColumn(b.column("i16"), n, i => BigInt(i16(i)))
      checkColumn(b.column("i32"), n, i => BigInt(i32(i)))
      checkColumn(b.column("i64"), n, i => BigInt(i64(i)))
      checkColumn(b.column("f32"), n, i => f32(i))
      checkColumn(b.column("f64"), n, i => f64(i))
      checkColumn(b.column("day"), n, i => BigInt(days(i)))
      checkColumn(b.column("ts"), n, i => BigInt(i64(i)))
      checkColumn(b.column("dec32"), n, i => BigInt(dec32(i)))
      checkColumn(b.column("dec64"), n, i => BigInt(dec64(i)))
      checkColumn(b.column("dec128"), n, i => BigInt(dec64(i)))
      checkColumn(b.column("dec256"), n, i => BigInt(dec64(i)))
      checkColumn(b.column("s"), n, i => strs(i))
    }

    test(s"write ${n} rows of Parquet decimals and a sliced string column") {
      val schema = ParquetSchema
        .builder()
        .optional("dec9", ParquetType.decimal(9, 2))
        .optional("dec18", ParquetType.decimal(18, 2))
        .optional("s", ParquetType.STRING)
        .build()
      def f(name: String) = schema.field(name).get
      val dec9            = ints(n, -999999999, 999999999)
      val dec18           = longs(n).map(_ % 999999999999999999L)
      // Offsets that start past 0, as in a column sliced out of a larger batch
      val strs    = Array.tabulate(n)(i => "x" * (i % 5))
      val data    = "skipped".getBytes ++ strs.flatMap(_.getBytes("UTF-8"))
      val offsets = strs.scanLeft(7)(_ + _.length)
      val ns      = nulls(n)
      val batch   = ColumnBatch(
        n,
        IndexedSeq[ColumnVector](
          IntColumn(f("dec9"), dec9, ns),
          LongColumn(f("dec18"), dec18, ns),
          BinaryColumn(f("s"), offsets, data, ns)
        )
      )
      val r = readStream(Arrow.toStreamBytes(schema, Seq(batch), opts))
      checkAligned(r)
      r.field("dec9").params("bitWidth") shouldBe 128
      val b = r.batches.head
      checkColumn(b.column("dec9"), n, i => BigInt(dec9(i)))
      checkColumn(b.column("dec18"), n, i => BigInt(dec18(i)))
      checkColumn(b.column("s"), n, i => strs(i))
      b.column("s").offsets.head shouldBe 0
    }

  end for

end ArrowFixedWidthTest
