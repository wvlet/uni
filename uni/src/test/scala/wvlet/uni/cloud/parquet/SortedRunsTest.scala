package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.cloud.parquet.writer.DatasetSort
import wvlet.uni.cloud.parquet.writer.SortedRuns
import wvlet.uni.test.UniTest

import scala.collection.mutable

class SortedRunsTest extends UniTest:

  private val schema = ParquetSchema.fromColumns(
    "schema",
    Seq(ParquetColumn("k", ParquetType.INT64, Repetition.OPTIONAL))
  )

  private def batch(keys: Seq[Long]): ColumnBatch = ColumnBatch(
    keys.size,
    IndexedSeq(ColumnVector.LongColumn(schema.fields.head, keys.toArray, null))
  )

  private def keysOf(b: ColumnBatch): Seq[Long] = (0 until b.numRows).map(
    b.columns.head.getValue(_).asInstanceOf[Long]
  )

  /** Sorts batches with this budget; returns the rows, the runs written, and the most open */
  private def sorted(batches: Seq[Seq[Long]], maxBytes: Long): (Seq[Long], Int, Int) =
    val runs    = mutable.Map.empty[Int, Seq[ColumnBatch]]
    var written = 0
    var open    = 0
    var maxOpen = 0
    val out     = Seq.newBuilder[Long]
    val s       = SortedRuns[Int](
      DatasetSort(schema, Seq(ParquetSortKey.asc("k"))),
      maxBytes,
      batches =>
        val all = batches.toList
        written += 1
        runs(written) = all
        written
      ,
      run =>
        open += 1
        maxOpen = math.max(maxOpen, open)
        runs(run).iterator
      ,
      run =>
        open -= 1
        runs.remove(run).isDefined shouldBe true
      ,
      b => out ++= keysOf(b)
    )
    batches.foreach(b => s.add(batch(b)))
    s.finish()
    runs.size shouldBe open
    (out.result(), written, maxOpen)

  end sorted

  test("merge more runs than the fan-in in passes") {
    val batches  = (0 until 100).map(i => (0 until 50).map(j => (i * 31L + j * 977L) % 1009L))
    val expected = batches.flatten.sorted
    // Every batch passes the budget, and each pass replaces 32 runs by one
    val (rows, written, maxOpen) = sorted(batches, 1)
    rows shouldBe expected
    written shouldBe 103
    maxOpen shouldBe SortedRuns.MaxFanIn
    // All in memory
    sorted(batches, Long.MaxValue) shouldBe (expected, 0, 0)
  }

  test("sort batches larger than an output batch") {
    val rows = (0 until 3 * SortedRuns.BatchRows + 5).map(i => (i * 7919L) % 100003L)
    sorted(Seq(rows, Nil, rows.reverse), 1)._1 shouldBe (rows ++ rows).sorted
    sorted(Seq(Nil), 1) shouldBe (Nil, 0, 0)
  }

end SortedRunsTest
