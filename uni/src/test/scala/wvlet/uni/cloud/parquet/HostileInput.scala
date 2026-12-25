package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.format.CompressionCodec
import wvlet.uni.cloud.parquet.format.DataPageHeader
import wvlet.uni.cloud.parquet.format.DictionaryPageHeader
import wvlet.uni.cloud.parquet.format.Encoding
import wvlet.uni.cloud.parquet.format.MetadataEncoder
import wvlet.uni.cloud.parquet.format.PageHeader
import wvlet.uni.cloud.parquet.format.PageType
import wvlet.uni.weaver.Weaver

/**
  * Builders of crafted Parquet files for the hostile-input tests: pages with value counts their
  * bytes don't back, written into the chunk of a small template file
  */
object HostileInput:
  case class OptLong(v: Option[Long]) derives Weaver
  case class Str(s: String) derives Weaver
  case class OptBool(b: Option[Boolean]) derives Weaver
  case class OptLongList(xs: Seq[Option[Long]]) derives Weaver

  private inline def template[A: Weaver](row: A): Array[Byte] = Parquet.writeBytes(
    Seq(row),
    ParquetWriteOptions.default.noCompression().noDictionary()
  )

  lazy val optLongFile: Array[Byte] = template(OptLong(Some(1L)))
  lazy val strFile: Array[Byte]     = template(Str("a"))
  lazy val optBoolFile: Array[Byte] = template(OptBool(Some(true)))
  // xs.list.element: repetition level 1, definition level 2 (1 is a null element)
  lazy val listFile: Array[Byte] = template(OptLongList(Seq(Some(1L))))

  def le32(n: Int): Array[Byte] = Array[Byte](
    n.toByte,
    (n >>> 8).toByte,
    (n >>> 16).toByte,
    (n >>> 24).toByte
  )

  def varint(v: Long): Array[Byte] =
    val out = Array.newBuilder[Byte]
    var x   = v
    while (x & ~0x7fL) != 0 do
      out += ((x & 0x7f) | 0x80).toByte
      x >>>= 7
    out += x.toByte
    out.result()

  def zigzag(v: Long): Long = (v << 1) ^ (v >> 63)

  /** An RLE run of `n` copies of a value of at most 8 bits */
  def rleRun(n: Int, value: Int): Array[Byte] = varint(n.toLong << 1) :+ value.toByte

  /** Definition levels of a data page v1: a 4-byte length, then the RLE runs */
  def levels(runs: Array[Byte]): Array[Byte] = le32(runs.length) ++ runs

  def dataPage(numValues: Int, encoding: Encoding, body: Array[Byte]): Array[Byte] =
    MetadataEncoder.pageHeader(
      PageHeader(
        PageType.DATA_PAGE,
        body.length,
        body.length,
        None,
        Some(DataPageHeader(numValues, encoding, Encoding.RLE, Encoding.RLE)),
        None,
        None
      )
    ) ++ body

  def dictionaryPage(numValues: Int, body: Array[Byte]): Array[Byte] =
    MetadataEncoder.pageHeader(
      PageHeader(
        PageType.DICTIONARY_PAGE,
        body.length,
        body.length,
        None,
        None,
        None,
        Some(DictionaryPageHeader(numValues, Encoding.PLAIN))
      )
    ) ++ body

  /**
    * The one-column `template` file with `chunk` as its column chunk at offset 4, declaring
    * `numRows` rows (and values). `length` overrides the chunk length the footer declares, and
    * `numValues` the chunk's value count.
    */
  def withChunk(
      template: Array[Byte],
      numRows: Long,
      chunk: Array[Byte],
      dictionary: Boolean = false,
      length: Option[Long] = None,
      numValues: Option[Long] = None,
      codec: CompressionCodec = CompressionCodec.UNCOMPRESSED
  ): Array[Byte] =
    val meta = Parquet.open(template).metadata
    val rg   = meta.rowGroups.head
    val col  = rg
      .columns
      .head
      .copy(
        codec = codec,
        numValues = numValues.getOrElse(numRows),
        dataPageOffset = 4,
        dictionaryPageOffset = Option.when(dictionary)(4L),
        totalCompressedSize = length.getOrElse(chunk.length.toLong),
        totalUncompressedSize = chunk.length,
        statistics = None,
        offsetIndexOffset = None,
        offsetIndexLength = None,
        columnIndexOffset = None,
        columnIndexLength = None,
        bloomFilterOffset = None,
        bloomFilterLength = None
      )
    val footer = MetadataEncoder.fileMetaData(
      meta.copy(
        numRows = numRows,
        rowGroups = IndexedSeq(rg.copy(numRows = numRows, columns = IndexedSeq(col)))
      )
    )
    "PAR1".getBytes("UTF-8") ++ chunk ++ footer ++ le32(footer.length) ++ "PAR1".getBytes("UTF-8")

  end withChunk

  /**
    * An OPTIONAL INT64 page of `n` entries, all null or all set, and `valueBytes` bytes of values
    */
  def optLongPage(n: Int, nulls: Boolean, valueBytes: Int): Array[Byte] =
    val run =
      if nulls then
        0
      else
        1
    withChunk(
      optLongFile,
      n.toLong,
      dataPage(n, Encoding.PLAIN, levels(rleRun(n, run)) ++ new Array[Byte](valueBytes))
    )

  /** A page of [[listFile]] holding one row: a list of `n` null elements, in a few bytes of RLE */
  def nullElementsPage(n: Int): Array[Byte] = dataPage(
    n,
    Encoding.PLAIN,
    levels(rleRun(1, 0) ++ rleRun(n - 1, 1)) ++ levels(rleRun(n, 1))
  )

  /** [[listFile]] with `rows` rows, each a list of `n` null elements on a page of its own */
  def nullElementLists(rows: Int, n: Int): Array[Byte] = withChunk(
    listFile,
    rows.toLong,
    Array.fill(rows)(nullElementsPage(n)).flatten,
    numValues = Some(rows.toLong * n)
  )

  /** DELTA_BINARY_PACKED bytes of `values`: blocks of 128 values in 4 miniblocks */
  def deltaPacked(values: Array[Long]): Array[Byte] =
    val out = Array.newBuilder[Byte]
    out ++= varint(128)
    out ++= varint(4)
    out ++= varint(values.length)
    out ++= varint(zigzag(values.headOption.getOrElse(0L)))
    val deltas = values.indices.drop(1).map(i => values(i) - values(i - 1)).toArray
    deltas
      .grouped(128)
      .foreach { block =>
        val min = block.min
        out ++= varint(zigzag(min))
        val minis  = block.grouped(32).toSeq
        val widths = (0 until 4).map { m =>
          if m < minis.size then
            64 - java.lang.Long.numberOfLeadingZeros(minis(m).map(_ - min).max)
          else
            0
        }
        widths.foreach(w => out += w.toByte)
        minis
          .zip(widths)
          .foreach { (mini, w) =>
            // 32 values of w bits each, least significant bit first
            val bits = new Array[Byte](4 * w)
            mini
              .padTo(32, min)
              .zipWithIndex
              .foreach { (d, i) =>
                val v = d - min
                var b = 0
                while b < w do
                  if ((v >>> b) & 1L) != 0 then
                    val at = i * w + b
                    bits(at / 8) = (bits(at / 8) | (1 << (at % 8))).toByte
                  b += 1
              }
            out ++= bits
          }
      }
    out.result()

  end deltaPacked

  /**
    * A DELTA_BYTE_ARRAY page of `n` values: the first has `len` bytes, and each later one repeats
    * all of them as its prefix, so the page decodes to `n * len` bytes from a few kilobytes
    */
  def prefixBomb(n: Int, len: Int): Array[Byte] =
    val prefixes =
      Array.tabulate(n)(i =>
        if i == 0 then
          0L
        else
          len.toLong
      )
    val suffixes =
      Array.tabulate(n)(i =>
        if i == 0 then
          len.toLong
        else
          0L
      )
    deltaPacked(prefixes) ++ deltaPacked(suffixes) ++ Array.fill(len)('x'.toByte)

end HostileInput
