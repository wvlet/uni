package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ColumnVector.*

/**
  * A row as a read returned it: its values, and for binary columns the entry in the dictionary and
  * the size of that dictionary. Tests compare many rows, so the text is only made to show one.
  */
private[parquet] class ReadRow(
    private val names: IndexedSeq[String],
    private val values: Array[Any],
    // Two numbers for each column: the entry, and the size of the dictionary
    private val entries: Array[Int]
):
  def sameAs(that: ReadRow): Boolean =
    ((names eq that.names) || names == that.names) &&
      java.util.Arrays.equals(entries, that.entries) && {
        var i = 0
        while i < values.length && ReadRow.sameValue(values(i), that.values(i)) do
          i += 1
        i == values.length
      }

  override def toString: String = names
    .indices
    .map { i =>
      val value = ParquetJson.fromRow(Map("v" -> values(i))).toJSON
      s"${names(i)}=${value}#${entries(2 * i)}/${entries(2 * i + 1)}"
    }
    .mkString(",")

end ReadRow

private[parquet] object ReadRow:
  /** @param dictionarySizes whether rows from dictionaries of different sizes differ */
  def all(batches: Iterator[ColumnBatch], dictionarySizes: Boolean): IndexedSeq[ReadRow] =
    batches
      .flatMap { b =>
        val names = b.columns.map(_.name).toIndexedSeq
        Iterator.range(0, b.numRows).map(row(b, names, _, dictionarySizes))
      }
      .toIndexedSeq

  private def row(
      b: ColumnBatch,
      names: IndexedSeq[String],
      row: Int,
      dictionarySizes: Boolean
  ): ReadRow =
    val values  = new Array[Any](names.size)
    val entries = new Array[Int](2 * names.size)
    var i       = 0
    b.columns
      .foreach { v =>
        values(i) = v.getValue(row)
        v match
          case c: BinaryColumn =>
            val entry = c.dictionaryIndex(row)
            entries(2 * i) = entry
            // A batch of nulls only has no rows from a dictionary, so its size may be 0
            if dictionarySizes && entry >= 0 then
              entries(2 * i + 1) = c.dictionarySize
          case _ =>
        i += 1
      }
    ReadRow(names, values, entries)

  /** The first row that differs, or that only one of the two has */
  def firstDifference(a: IndexedSeq[ReadRow], b: IndexedSeq[ReadRow]): Option[Int] =
    val n = math.min(a.size, b.size)
    var i = 0
    while i < n && a(i).sameAs(b(i)) do
      i += 1
    Option.when(i < n || a.size != b.size)(i)

  /**
    * Stricter than `==`, which takes 0.0 and -0.0, or 1.0 and 1.00 as decimals, for the same value,
    * and NaN or two equal arrays for different ones
    */
  def sameValue(a: Any, b: Any): Boolean =
    (a, b) match
      case (x: Double, y: Double) =>
        java.lang.Double.compare(x, y) == 0
      case (x: Float, y: Float) =>
        java.lang.Float.compare(x, y) == 0
      case (x: Array[Byte], y: Array[Byte]) =>
        java.util.Arrays.equals(x, y)
      case (x: BigDecimal, y: BigDecimal) =>
        x.bigDecimal.equals(y.bigDecimal)
      case (x: Map[?, ?], y: Map[?, ?]) =>
        // In order
        x.size == y.size &&
        x.iterator
          .zip(y.iterator)
          .forall { case ((k, v), (l, w)) =>
            sameValue(k, l) && sameValue(v, w)
          }
      case (x: Seq[?], y: Seq[?]) =>
        x.size == y.size && x.iterator.zip(y.iterator).forall(sameValue(_, _))
      case _ =>
        a == b

end ReadRow
