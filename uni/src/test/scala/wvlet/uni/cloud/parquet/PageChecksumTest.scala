package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ParquetFilter.col
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.cloud.parquet.io.ByteReader
import wvlet.uni.cloud.parquet.thrift.CompactProtocol
import wvlet.uni.cloud.parquet.thrift.CompactWriter
import wvlet.uni.io.CRC32
import wvlet.uni.io.FileSystemInit
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

case class ChecksumRow(id: Long, name: String, tags: Seq[Int], note: Option[String]) derives Weaver

object PageChecksumTest:
  /** A page of a file: its column, its position in the column chunk, and its header and bytes */
  case class Page(column: String, index: Int, header: PageHeader, body: Array[Byte]):
    def isDictionary: Boolean = header.pageType == PageType.DICTIONARY_PAGE
    def actualCrc: Int        = CRC32.compute(body)

  private def chunkPages(file: Array[Byte], chunk: ColumnChunkMeta): Seq[Page] =
    val start = chunk.dictionaryPageOffset.filter(_ > 0).getOrElse(chunk.dataPageOffset).toInt
    val end   = start + chunk.totalCompressedSize.toInt
    val pages = Seq.newBuilder[Page]
    var pos   = start
    var i     = 0
    while pos < end do
      val r      = ByteReader(file, pos, end)
      val header = MetadataDecoder.pageHeader(CompactProtocol.readStruct(r))
      val body   = file.slice(r.pos, r.pos + header.compressedSize)
      pages += Page(chunk.path.head, i, header, body)
      pos = r.pos + header.compressedSize
      i += 1
    pages.result()

  def pages(file: Array[Byte]): Seq[Page] =
    val f = Parquet.open(file)
    try f.rowGroups.flatMap(_.columns).flatMap(chunkPages(file, _))
    finally f.close()

  /** The header, of a data page v2 too, which Uni doesn't write */
  private def encode(h: PageHeader): Array[Byte] =
    h.dataPageV2 match
      case None =>
        MetadataEncoder.pageHeader(h)
      case Some(d) =>
        val w = CompactWriter()
        w.struct {
          w.i32(1, h.pageType.id)
          w.i32(2, h.uncompressedSize)
          w.i32(3, h.compressedSize)
          h.crc.foreach(w.i32(4, _))
          w.structField(8) {
            w.i32(1, d.numValues)
            w.i32(2, d.numNulls)
            w.i32(3, d.numRows)
            w.i32(4, d.encoding.id)
            w.i32(5, d.definitionLevelsByteLength)
            w.i32(6, d.repetitionLevelsByteLength)
          }
        }
        w.toByteArray

  /** The file with the CRC that `crc` gives each page */
  def withCrc(file: Array[Byte])(crc: Page => Option[Int]): Array[Byte] =
    val f    = Parquet.open(file)
    val meta = f.metadata
    f.close()
    val out   = java.io.ByteArrayOutputStream()
    val magic = "PAR1".getBytes("UTF-8")
    out.write(magic)
    val groups = meta
      .rowGroups
      .map { g =>
        g.copy(columns =
          g.columns
            .map { c =>
              val start                   = out.size.toLong
              var dict: Option[Long]      = None
              var dataStart: Option[Long] = None
              chunkPages(file, c).foreach { p =>
                if p.isDictionary then
                  dict = Some(out.size.toLong)
                else if dataStart.isEmpty then
                  dataStart = Some(out.size.toLong)
                out.write(encode(p.header.copy(crc = crc(p))))
                out.write(p.body)
              }
              c.copy(
                dataPageOffset = dataStart.getOrElse(start),
                dictionaryPageOffset = dict,
                totalCompressedSize = out.size - start,
                offsetIndexOffset = None,
                offsetIndexLength = None,
                columnIndexOffset = None,
                columnIndexLength = None,
                bloomFilterOffset = None,
                bloomFilterLength = None
              )
            }
        )
      }
    val footer = MetadataEncoder.fileMetaData(meta.copy(rowGroups = groups))
    val n      = footer.length
    out.write(footer)
    out.write(Array[Byte](n.toByte, (n >>> 8).toByte, (n >>> 16).toByte, (n >>> 24).toByte))
    out.write(magic)
    out.toByteArray

  end withCrc

  /** The file with a wrong CRC on the pages `bad` selects, and the right one on the others */
  def damaged(file: Array[Byte])(bad: Page => Boolean): Array[Byte] =
    withCrc(file) { p =>
      Some(
        if bad(p) then
          p.actualCrc ^ 1
        else
          p.actualCrc
      )
    }

end PageChecksumTest

class PageChecksumTest extends UniTest:
  import PageChecksumTest.*
  FileSystemInit.init()

  private val verify = ParquetReadOptions.default.withVerifyChecksums(true)

  private val data = (0 until 2000).map { i =>
    ChecksumRow(i, s"name-${i % 10}", Seq(i % 3, i % 5), Option.when(i % 4 != 0)(s"note-${i % 7}"))
  }

  private def write(codec: CompressionCodec): Array[Byte] = Parquet.writeBytes(
    data,
    ParquetWriteOptions.default.withCompression(codec).withPageSize(512).withWriteChecksums(true)
  )

  private val file = write(CompressionCodec.SNAPPY)

  private def rows(file: Array[Byte], options: ParquetReadOptions): Seq[Map[String, Any]] =
    val f = Parquet.open(file)
    try f.readRows(options).toIndexedSeq
    finally f.close()

  private def mustFail(column: String)(body: => Any): Unit =
    val e = intercept[ParquetException](body)
    e.getMessage shouldContain s"column ${column}"
    e.getMessage shouldContain "CRC"

  for name <- Seq(
      "datapage_v1-uncompressed-checksum",
      "datapage_v1-snappy-compressed-checksum",
      "plain-dict-uncompressed-checksum",
      "rle-dict-snappy-checksum"
    )
  do
    test(s"accept the matching CRCs of ${name}") {
      val bytes = TestFiles.bytes(s"apache/${name}.parquet")
      // The data pages v2 of rle-dict-snappy-checksum carry no CRC
      val crcs = pages(bytes).flatMap(p => p.header.crc.map(_ == p.actualCrc))
      crcs.nonEmpty shouldBe true
      crcs.forall(identity) shouldBe true
      val all = rows(bytes, verify.withBinaryAsString(true))
      all.nonEmpty shouldBe true
      all shouldBe rows(bytes, ParquetReadOptions.default.withBinaryAsString(true))
    }

  for (name, column) <- Seq(
      "datapage_v1-corrupt-checksum"           -> "a",
      "rle-dict-uncompressed-corrupt-checksum" -> "long_field"
    )
  do
    test(s"reject the corrupt page of ${name} only when verifying") {
      val bytes = TestFiles.bytes(s"apache/${name}.parquet")
      rows(bytes, ParquetReadOptions.default).nonEmpty shouldBe true
      mustFail(column)(rows(bytes, verify))
    }

  test("write the CRC of every page, for every codec") {
    for codec <- Seq(
        CompressionCodec.UNCOMPRESSED,
        CompressionCodec.SNAPPY,
        CompressionCodec.LZ4_RAW,
        CompressionCodec.ZSTD,
        CompressionCodec.GZIP
      )
    do
      val bytes = write(codec)
      val all   = pages(bytes)
      all.exists(_.isDictionary) shouldBe true
      all.forall(p => p.header.crc.contains(p.actualCrc)) shouldBe true
      rows(bytes, verify) shouldBe rows(bytes, ParquetReadOptions.default)
  }

  test("write no CRC when it is turned off") {
    val bytes = Parquet.writeBytes(data, ParquetWriteOptions.default.withWriteChecksums(false))
    pages(bytes).forall(_.header.crc.isEmpty) shouldBe true
    rows(bytes, verify).size shouldBe data.size
  }

  test("accept pages without a CRC next to pages with one") {
    val bytes = withCrc(file)(p => Option.when(p.index % 2 == 0)(p.actualCrc))
    rows(bytes, verify).size shouldBe data.size
  }

  test("check the data and dictionary pages of every kind of column") {
    for
      column <- Seq("id", "name", "tags", "note")
      dict   <- Seq(true, false)
      if pages(file).exists(p => p.column == column && p.isDictionary == dict)
    do
      val bad = damaged(file)(p => p.column == column && p.isDictionary == dict)
      rows(bad, ParquetReadOptions.default).size shouldBe data.size
      val path =
        if column == "tags" then
          "tags.list.element"
        else
          column
      mustFail(path)(rows(bad, verify))
      mustFail(path)(rows(bad, verify.withBatchSize(10)))
      mustFail(path)(Parquet.open(bad).readAs[ChecksumRow](verify).toSeq)
      mustFail(path)(Parquet.open(bad).readRowGroup(0, verify))
  }

  test("check the last page") {
    val last = pages(file).filter(_.column == "name").last.index
    mustFail("name")(rows(damaged(file)(p => p.column == "name" && p.index == last), verify))
  }

  test("check dictionary pages of columns read as dictionary codes only") {
    for
      dict    <- Seq(true, false)
      options <- Seq(verify, verify.withFilter(col("id") < 100L))
    do
      val bad = damaged(file)(p => p.column == "name" && p.isDictionary == dict)
      def read(o: ParquetReadOptions) =
        Parquet.open(bad).readBatches(o.withDictionaryCodesOnly("name")).map(_.numRows).sum
      read(options.withVerifyChecksums(false)) shouldBe
        rows(bad, options.withVerifyChecksums(false)).size
      mustFail("name")(read(options))
  }

  test("check the pages a filtered read decodes") {
    val filter = verify.withFilter(col("id") < 100L)
    rows(file, filter).size shouldBe 100
    for
      column <- Seq("id", "name", "note")
      dict   <- Seq(true, false)
      if pages(file).exists(p => p.column == column && p.isDictionary == dict)
    do
      val bad = damaged(file)(p => p.column == column && p.isDictionary == dict)
      rows(bad, filter.withVerifyChecksums(false)).size shouldBe 100
      mustFail(column)(rows(bad, filter))
  }

  test("check the dictionary page of a fixed-width column read for the selected rows") {
    val rowsIn = (0 until 5000).map(i => Map[String, Any]("id" -> i * 2L, "k" -> i % 10))
    val schema = ParquetSchema
      .builder("r")
      .required("id", ParquetType.INT64)
      .required("k", ParquetType.INT32)
      .build()
    val out = java.io.ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, schema)
    rowsIn.foreach(w.write)
    w.close()
    val bad    = damaged(out.toByteArray)(p => p.column == "k" && p.isDictionary)
    val filter = verify.withFilter(col("id") === 14L)
    mustFail("k")(rows(bad, filter))
    // No row is selected, so the dictionary isn't decoded, nor the data pages
    rows(bad, verify.withFilter(col("id") === 7L)) shouldBe Seq.empty
  }

  test("leave the pages a filtered read skips unchecked") {
    val last   = pages(file).filter(_.column == "name").last.index
    val bad    = damaged(file)(p => p.column == "name" && p.index == last)
    val filter = verify.withFilter(col("id") < 10L)
    rows(bad, filter).size shouldBe 10
    mustFail("name")(rows(bad, verify.withFilter(col("id") >= 1990L)))
  }

  test("leave the columns that are not read unchecked") {
    val bad = damaged(file)(_.column == "name")
    rows(bad, verify.withColumns("id", "note")).size shouldBe data.size
  }

  test("check the pages of an asynchronous read") {
    val bad  = damaged(file)(p => p.column == "note" && !p.isDictionary)
    val good = Parquet.open(file)
    good
      .readAllRowsAsync(verify)
      .flatMap { all =>
        all.size shouldBe data.size
        Parquet.open(bad).readAllRowsAsync(verify)
      }
      .map(_ => Option.empty[Throwable])
      .recover { case e: ParquetException =>
        Some(e)
      }
      .map { e =>
        e.map(_.getMessage).getOrElse("") shouldContain "column note"
      }
  }

  test("check the levels and values of data pages v2") {
    val v2 = TestFiles.bytes("apache/datapage_v2.snappy.parquet")
    pages(v2).exists(_.header.pageType == PageType.DATA_PAGE_V2) shouldBe true
    val good = damaged(v2)(_ => false)
    rows(good, verify) shouldBe rows(v2, ParquetReadOptions.default)
    for
      column <- pages(v2).map(_.column).distinct
      o      <- Seq(verify, verify.withFilter(col("a") === "abc"))
    do
      val bad = damaged(v2)(p => p.column == column && p.header.pageType == PageType.DATA_PAGE_V2)
      rows(bad, o.withVerifyChecksums(false)).nonEmpty shouldBe true
      val e = intercept[ParquetException](rows(bad, o))
      e.getMessage shouldContain s"column ${column}"
  }

end PageChecksumTest
