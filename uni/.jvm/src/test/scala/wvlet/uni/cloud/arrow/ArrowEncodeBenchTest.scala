package wvlet.uni.cloud.arrow

import wvlet.uni.cloud.parquet.ColumnVector
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.log.LogSupport
import wvlet.uni.test.UniTest

import java.security.MessageDigest

/**
  * Encode time of 10M-row fixed-width columns, and a digest of each body to compare revisions. Run
  * with UNI_ARROW_BENCH=1 `./sbt "uniJVM/testOnly *ArrowEncodeBenchTest"`.
  */
class ArrowEncodeBenchTest extends UniTest with LogSupport:
  import ArrowType as T

  test("time the Arrow encoder on 10M-row columns") {
    if !sys.env.get("UNI_ARROW_BENCH").contains("1") then
      skip("a benchmark; set UNI_ARROW_BENCH=1 to run it")
    val n      = sys.env.get("UNI_ARROW_BENCH_ROWS").map(_.toInt).getOrElse(10_000_000)
    val rounds = sys.env.get("UNI_ARROW_BENCH_ROUNDS").map(_.toInt).getOrElse(30)
    val nulls  = Array.tabulate(n)(_ % 10 == 3)
    val ints   = Array.tabulate(n)(i => i * 31 - 7)
    val longs  = Array.tabulate(n)(i => (i - n / 2) * 0x9e3779b97L)
    val dec18  = longs.map(_ % 999999999999999999L)
    val dec9   = ints.map(_ % 999999999).map(_.toLong)
    val dbls   = Array.tabulate(n)(_ * 0.5)
    val strs   = Array.tabulate(n + 1)(i => i * 3)
    val data   = new Array[Byte](n * 3)

    val cases: Seq[(String, ArrowType, ParquetField => ColumnVector)] = Seq(
      ("int32", T.Int(32, true), f => IntColumn(f, ints, nulls)),
      ("int64", T.Int(64, true), f => LongColumn(f, longs, nulls)),
      ("double", T.FloatingPoint(64), f => DoubleColumn(f, dbls, nulls)),
      ("date32", T.Date32, f => IntColumn(f, ints, nulls)),
      ("timestamp", T.Timestamp(ArrowTimeUnit.MICROSECOND, None), f => LongColumn(f, longs, nulls)),
      ("decimal32", T.Decimal(9, 2, 32), f => LongColumn(f, dec9, nulls)),
      ("decimal64", T.Decimal(18, 2, 64), f => LongColumn(f, dec18, nulls)),
      ("decimal128", T.Decimal(18, 2, 128), f => LongColumn(f, dec18, nulls)),
      ("utf8", T.Utf8, f => BinaryColumn(f, strs, data, nulls))
    )

    val prepared = cases.map { (name, tpe, make) =>
      val field  = ArrowField(name, tpe, nullable = true)
      val schema = ArrowSchema(IndexedSeq(field))
      val pq     = schema.toParquet.fields(0)
      val plan   = ArrowPlan.withArrow(ArrowPlan.of(pq, false), field)
      (name, plan, make(pq))
    }
    val encoder = BatchEncoder(ArrowWriteOptions.default.withAlignment(64))
    val best    = Array.fill(prepared.size)(Long.MaxValue)
    var round   = 0
    while round < rounds do
      // Interleave the types, so machine load drifts evenly over them
      prepared
        .zipWithIndex
        .foreach { case ((_, plan, v), k) =>
          val t0 = System.nanoTime()
          encoder.encode(IndexedSeq(plan), Array(v), n)
          best(k) = math.min(best(k), System.nanoTime() - t0)
        }
      round += 1
    prepared
      .zipWithIndex
      .foreach { case ((name, plan, v), k) =>
        val (_, body) = encoder.encode(IndexedSeq(plan), Array(v), n)
        val md        = MessageDigest.getInstance("SHA-256")
        md.update(body.array, 0, body.size)
        val digest = md.digest().take(8).map(b => f"${b & 0xff}%02x").mkString
        info(f"${name}%-10s ${best(k) / 1e6}%8.2f ms  ${body.size}%10d bytes  ${digest}")
      }
  }

end ArrowEncodeBenchTest
