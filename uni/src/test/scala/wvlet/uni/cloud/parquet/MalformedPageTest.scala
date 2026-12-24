package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.column.BinaryBuffer
import wvlet.uni.cloud.parquet.column.ChunkInput
import wvlet.uni.cloud.parquet.column.ColumnChunkCursor
import wvlet.uni.cloud.parquet.column.SelectiveCursor
import wvlet.uni.cloud.parquet.encoding.DeltaDecoder
import wvlet.uni.cloud.parquet.encoding.ValueDecoder
import wvlet.uni.cloud.parquet.format.CompressionCodec
import wvlet.uni.cloud.parquet.format.Encoding
import wvlet.uni.cloud.parquet.format.MetadataDecoder
import wvlet.uni.cloud.parquet.format.MetadataEncoder
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.io.ByteReader
import wvlet.uni.cloud.parquet.thrift.CompactProtocol
import wvlet.uni.io.FileSystemInit
import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen
import wvlet.uni.weaver.Weaver

object MalformedPageTest:
  case class Value(id: Long) derives Weaver

  /**
    * A one-column, one-page file whose page header claims `uncompressedSize`, with the footer
    * rewritten to match the new header's length
    */
  def withUncompressedSize(codec: CompressionCodec, uncompressedSize: Int): Array[Byte] =
    val file = Parquet.writeBytes(
      (0 until 100).map(i => Value(i)),
      ParquetWriteOptions.default.withCompression(codec).noDictionary()
    )
    val meta   = Parquet.open(file).metadata
    val chunk  = meta.rowGroups.head.columns.head
    val r      = ByteReader(file, chunk.dataPageOffset.toInt, file.length)
    val header = MetadataDecoder.pageHeader(CompactProtocol.readStruct(r))
    val body   = file.slice(r.pos, r.pos + header.compressedSize)
    val page = MetadataEncoder.pageHeader(header.copy(uncompressedSize = uncompressedSize)) ++ body
    val footer = MetadataEncoder.fileMetaData(
      meta.copy(rowGroups =
        IndexedSeq(
          meta
            .rowGroups
            .head
            .copy(columns =
              IndexedSeq(
                chunk.copy(
                  dataPageOffset = 4,
                  totalCompressedSize = page.length,
                  offsetIndexOffset = None,
                  offsetIndexLength = None,
                  columnIndexOffset = None,
                  columnIndexLength = None
                )
              )
            )
        )
      )
    )
    val n   = footer.length
    val len = Array[Byte](n.toByte, (n >>> 8).toByte, (n >>> 16).toByte, (n >>> 24).toByte)
    "PAR1".getBytes("UTF-8") ++ page ++ footer ++ len ++ "PAR1".getBytes("UTF-8")

  end withUncompressedSize

end MalformedPageTest

/**
  * Corrupt files the fuzz targets in [[ParquetFuzzTest]] found, and crafted files
  * ([[HostileInput]]) that are valid enough to reach an allocation sized by a declared count
  */
class MalformedPageTest extends UniTest:
  import MalformedPageTest.*
  import HostileInput.*

  FileSystemInit.init()

  private def rejects(
      file: Array[Byte],
      options: ParquetReadOptions = ParquetReadOptions.default
  ): ParquetException = intercept[ParquetException] {
    Parquet.open(file).readRows(options).foreach(_ => ())
  }

  test("a page claiming more bytes than its codec can decode to fails before allocating") {
    for codec <- Seq(
        CompressionCodec.SNAPPY,
        CompressionCodec.ZSTD,
        CompressionCodec.LZ4_RAW,
        CompressionCodec.GZIP
      )
    do
      // A valid file first, so the rewrite itself is not what fails
      Parquet.readRows(withUncompressedSize(codec, 800)).size shouldBe 100
      val e = intercept[ParquetException] {
        Parquet.readRows(withUncompressedSize(codec, Int.MaxValue - 64))
      }
      e.getMessage shouldContain "cannot hold"
  }

  test("a page header's uncompressed size counts against maxDecodedBytes before its buffer") {
    // Within what ZSTD may legally expand to, but past the budget: fails before the page buffer
    val file = withUncompressedSize(CompressionCodec.ZSTD, 2 * 1024 * 1024)
    for opts <- Seq(
        ParquetReadOptions.default,
        // The filter path decodes the filter's column first
        ParquetReadOptions.default.withFilter(ParquetFilter.col("id").isNotNull)
      )
    do
      val e = intercept[ParquetException] {
        Parquet.open(file).readRows(opts.withMaxDecodedBytes(1024 * 1024)).foreach(_ => ())
      }
      e.getMessage shouldContain "maxDecodedBytes"
  }

  test("a byte-array encoding on a column of booleans is unsupported, not a ClassCastException") {
    for enc <- Seq(Encoding.DELTA_BYTE_ARRAY, Encoding.DELTA_LENGTH_BYTE_ARRAY) do
      val out = ValueDecoder.newBuffer(PhysicalType.BOOLEAN, 4)
      val e   = intercept[ParquetException] {
        ValueDecoder.decode(
          enc,
          PhysicalType.BOOLEAN,
          0,
          Array[Byte](0, 0, 0, 0),
          0,
          4,
          1,
          out,
          None
        )
      }
      e.getMessage shouldContain "Unsupported"
  }

  test("Thrift lists and maps nested past the depth limit fail instead of overflowing the stack") {
    // Field 1 is a list whose one element is a list, and so on: 0x19 repeated
    val lists = Array.fill[Byte](100000)(0x19)
    intercept[ParquetException] {
      CompactProtocol.readStruct(ByteReader(lists, 0, lists.length))
    }.getMessage shouldContain "nested too deeply"
    // Field 1 is a map of one entry whose key and value are maps (0xbb), and so on
    val maps = Array[Byte](0x1b) ++ Array.fill(50000)(Array[Byte](0x01, 0xbb.toByte)).flatten
    intercept[ParquetException] {
      CompactProtocol.readStruct(ByteReader(maps, 0, maps.length))
    }.getMessage shouldContain "nested too deeply"
    // The same bytes as a file's footer
    val footer = lists.take(20000)
    val file = "PAR1".getBytes("UTF-8") ++ footer ++ le32(footer.length) ++ "PAR1".getBytes("UTF-8")
    intercept[ParquetException] {
      Parquet.open(file)
    }
  }

  test("crafted pages read back as written, so the hostile variants test the checks") {
    Parquet.readRows(optLongPage(3, nulls = false, valueBytes = 24)).size shouldBe 3
    Parquet.readRows(optLongPage(5, nulls = true, valueBytes = 0)) shouldBe
      Seq.fill(5)(Map("v" -> null))
    val strs = Parquet.readRows(
      withChunk(strFile, 300, dataPage(300, Encoding.DELTA_BYTE_ARRAY, prefixBomb(300, 5)))
    )
    strs.size shouldBe 300
    strs.last shouldBe Map("s" -> "xxxxx")
  }

  test("a page declaring 2^31 values in a few bytes fails before sizing a buffer by them") {
    val n = Int.MaxValue - 10
    // One RLE run of set definition levels and one value: before, a 16 GB array of row slots
    rejects(optLongPage(n, nulls = false, valueBytes = 8)).getMessage shouldContain
      "maxDecodedBytes"
    // One RLE run of nulls: before, an Int position per null
    rejects(optLongPage(n, nulls = true, valueBytes = 0)).getMessage shouldContain "maxDecodedBytes"
  }

  test("PLAIN values that the page's bytes can't hold are corrupt, within the budget too") {
    rejects(optLongPage(50000000, nulls = false, valueBytes = 8)).getMessage shouldContain
      "which need 400000000"
    // A dictionary page's count is bounded only by its bytes: 4 bytes per BYTE_ARRAY length
    val out = ValueDecoder.newBuffer(PhysicalType.BYTE_ARRAY, 16)
    intercept[ParquetException] {
      ValueDecoder.decodePlain(
        PhysicalType.BYTE_ARRAY,
        0,
        new Array[Byte](4),
        0,
        4,
        Int.MaxValue,
        out
      )
    }
    out.capacity shouldBe 16
    val dict = withChunk(
      strFile,
      1,
      dictionaryPage(Int.MaxValue, le32(0)) ++
        dataPage(1, Encoding.RLE_DICTIONARY, Array[Byte](0) ++ rleRun(1, 0)),
      dictionary = true
    )
    rejects(dict).getMessage shouldContain "bytes of values"
    intercept[ParquetException] {
      ValueDecoder.decodePlain(PhysicalType.BOOLEAN, 0, new Array[Byte](1), 0, 1, Int.MaxValue, out)
    }
  }

  test("a dictionary decoded beforehand stands for the first dictionary page only") {
    def dict(value: String) = dictionaryPage(1, le32(value.length) ++ value.getBytes("UTF-8"))
    val data                = dataPage(2, Encoding.RLE_DICTIONARY, Array[Byte](0) ++ rleRun(2, 0))
    val chunk               = dict("a") ++ data ++ dict("b") ++ data
    val meta                =
      Parquet
        .open(withChunk(strFile, 4, chunk, dictionary = true))
        .metadata
        .rowGroups
        .head
        .columns
        .head
    val field = Parquet.open(strFile).schema.columns.head
    def input = ChunkInput.OfArray(chunk, 0, chunk.length)
    val first = SelectiveCursor(field, meta.copy(encodings = Seq(Encoding.RLE_DICTIONARY)), input)
    first.decodedBound(4)
    first.decodedDictionary.isDefined shouldBe true
    for known <- Seq(None, first.decodedDictionary) do
      val c = ColumnChunkCursor(field, meta, input, 1024, 1024, decodedDictionary = known)
      c.fill(4, toEnd = true) shouldBe 4
      val b = c.take(4).values.asInstanceOf[BinaryBuffer]
      (0 until 4).map(i => String(b.data, b.offsets(i), b.length(i), "UTF-8")) shouldBe
        Seq("a", "a", "b", "b")
  }

  test("pages that decode past maxDecodedBytes fail, and read with a larger budget") {
    val file = Parquet.writeBytes(
      (0 until 100000).map(i => Value(i)),
      ParquetWriteOptions.default.noDictionary()
    )
    rejects(file, ParquetReadOptions.default.withMaxDecodedBytes(64 * 1024))
      .getMessage shouldContain "maxDecodedBytes"
    Parquet
      .readRows(file, ParquetReadOptions.default.withMaxDecodedBytes(8 * 1024 * 1024))
      .size shouldBe 100000
    // Valid RLE: a 10-byte page of 10M nulls
    val nulls = optLongPage(10000000, nulls = true, valueBytes = 0)
    rejects(nulls, ParquetReadOptions.default.withMaxDecodedBytes(1024 * 1024))
      .getMessage shouldContain "maxDecodedBytes"
  }

  test("DELTA_BYTE_ARRAY prefixes that expand a page many times over stop at the budget") {
    // 4 KB values repeated 100k times: 400 MB from a few KB
    val page = prefixBomb(100000, 4096)
    (page.length < 16 * 1024) shouldBe true
    val out = BinaryBuffer(16)
    intercept[ParquetException] {
      DeltaDecoder.decodeByteArray(page, 0, page.length, 100000, out, maxDataBytes = 1024 * 1024)
    }.getMessage shouldContain "maxDecodedBytes"
    (out.data.length <= 2 * 1024 * 1024) shouldBe true
    val file = withChunk(strFile, 100000, dataPage(100000, Encoding.DELTA_BYTE_ARRAY, page))
    rejects(file, ParquetReadOptions.default.withMaxDecodedBytes(8 * 1024 * 1024))
      .getMessage shouldContain "maxDecodedBytes"
  }

  test("a DELTA_BYTE_ARRAY page that doesn't fit with the rows before it ends the batch") {
    // Each page decodes 2 KB to 1 MB
    val page = dataPage(1000, Encoding.DELTA_BYTE_ARRAY, prefixBomb(1000, 1000))
    val file = withChunk(strFile, 3000, page ++ page ++ page)
    def sizes(hardLimit: Long, options: ParquetReadOptions): Seq[Int] =
      val f = Parquet.open(file)
      try
        f.batchHardLimit = hardLimit
        f.readBatches(options)
          .map { b =>
            b.columns(0).getValue(b.numRows - 1) shouldBe "x" * 1000
            b.numRows
          }
          .toSeq
      finally
        f.close()
    val default = ParquetReadOptions.default
    sizes(Int.MaxValue, default) shouldBe Seq(3000)
    sizes(2500 * 1000, default) shouldBe Seq(2000, 1000)
    sizes(1500 * 1000, default) shouldBe Seq(1000, 1000, 1000)
    val budget = default.withMaxDecodedBytes(1500 * 1000)
    sizes(Int.MaxValue, budget) shouldBe Seq(1000, 1000, 1000)
    // Rows handed out no longer count, so what is left of a page fits with the next one
    sizes(Int.MaxValue, budget.withBatchSize(600)) shouldBe Seq.fill(5)(600)
    sizes(1500 * 1000, default.withBatchSize(600)) shouldBe Seq.fill(5)(600)
    // Or it doesn't, and the batch ends with the page
    sizes(1100 * 1000, default.withBatchSize(600)) shouldBe Seq(600, 400, 600, 400, 600, 400)
  }

  test("a nullable column keeps its nulls in place when a batch ends before a page") {
    // Batches end inside pages, so the held page's nulls move with the rows
    val rows = (0 until 3000).map { i =>
      Map[String, Any](
        "v" -> (
          if i % 7 == 3 then
            null
          else
            i.toLong
        )
      )
    }
    val schema  = ParquetSchema.builder().optional("v", ParquetType.INT64).build()
    val out     = java.io.ByteArrayOutputStream()
    val options = ParquetWriteOptions.default.noDictionary().withPageSize(4 * 1024)
    val w       = Parquet.newRecordWriter(out, schema, options)
    try rows.foreach(w.write(_))
    finally w.close()
    for
      limit <- Seq(700, 1100, 1500)
      size  <- Seq(150, 300, 601)
    do
      val f = Parquet.open(out.toByteArray)
      try
        f.batchHardLimit = limit
        val batches = f.readBatches(ParquetReadOptions.default.withBatchSize(size)).toSeq
        val read    = batches.flatMap(b => (0 until b.numRows).map(b.columns(0).getValue(_)))
        read shouldBe rows.map(_("v"))
      finally
        f.close()
  }

  test("null list elements count what assembling them costs against maxDecodedBytes") {
    // Each 30-byte page is a row of 2^20 null elements: 2 MiB of levels, but about 27 MiB once
    // Assembly gives each element a value slot, a null flag, and its indexes
    val n    = 1 << 20
    val file = nullElementLists(4, n)
    (file.length < 1024) shouldBe true
    rejects(file, ParquetReadOptions.default.withMaxDecodedBytes(8 * 1024 * 1024))
      .getMessage shouldContain "maxDecodedBytes"
    val rows =
      Parquet
        .open(file)
        .readRows(ParquetReadOptions.default.withMaxDecodedBytes(256 * 1024 * 1024))
        .toSeq
    rows.size shouldBe 4
    rows.foreach { r =>
      r("xs") shouldMatch {
        case xs: Seq[?] if xs.size == n && xs.forall(_ == null) =>
      }
    }
  }

  test("a valid list column under a small budget reads in batches instead of failing") {
    val rows = (0 until 2000).map(i =>
      OptLongList(Seq.tabulate(500)(j => Some((i * 500 + j).toLong)))
    )
    val file    = Parquet.writeBytes(rows, ParquetWriteOptions.default.noDictionary())
    val opts    = ParquetReadOptions.default.withMaxDecodedBytes(16 * 1024 * 1024)
    val batches = Parquet.open(file).readBatches(opts).toSeq
    (batches.size > 1) shouldBe true
    batches.map(_.numRows).sum shouldBe 2000
    Parquet.open(file).readRows(opts).drop(1999).next()("xs") shouldMatch {
      case xs: Seq[?] if xs.size == 500 && xs.last == 999999L =>
    }
  }

  test("column chunk ranges past the end of the file fail without reading or planning them") {
    val page = dataPage(1, Encoding.PLAIN, levels(rleRun(1, 1)) ++ new Array[Byte](8))
    for len <- Seq(Long.MaxValue - 2, 1L << 62, page.length + 1000L) do
      val file = withChunk(optLongFile, 1, page, length = Some(len))
      rejects(file).getMessage shouldContain "invalid range"
      // Opened with a footer from elsewhere, the file size is unknown: the read must still fail
      val meta = Parquet.open(file).metadata
      intercept[ParquetException] {
        ParquetFile.open(ByteSource.ofBytes(file), meta).readRows().foreach(_ => ())
      }
  }

  test("an async read of a huge chunk with an unknown file size fails at the file's end") {
    val page = dataPage(1, Encoding.PLAIN, levels(rleRun(1, 1)) ++ new Array[Byte](8))
    val file = withChunk(optLongFile, 1, page, length = Some(1L << 62))
    val meta = Parquet.open(file).metadata
    ParquetFile
      .open(ByteSource.ofBytes(file), meta)
      .readAllRowsAsync()
      .map(_ => "read")
      .recover { case e: ParquetException =>
        "failed"
      }
      .map(_ shouldBe "failed")
  }

  test("byte ranges whose end overflows a Long are outside the source") {
    val src = ByteSource.ofBytes(new Array[Byte](16))
    for offset <- Seq(Long.MaxValue - 1, Long.MaxValue, 17L) do
      intercept[ParquetException] {
        src.read(offset, 10)
      }
    src.read(6, 10).length shouldBe 10
  }

  test("a row group read without columns can't claim more rows than a batch holds") {
    val page = dataPage(1, Encoding.PLAIN, levels(rleRun(1, 0)))
    val file = withChunk(optLongFile, 1L << 62, page)
    intercept[ParquetException] {
      Parquet.open(file).readBatches(ParquetReadOptions.default.withColumns()).foreach(_ => ())
    }.getMessage shouldContain "without columns"
  }

  test("RLE booleans decode in blocks across runs") {
    // Runs of 3000 trues and 2000 falses: longer than a block of the decoder
    val runs = rleRun(3000, 1) ++ rleRun(2000, 0)
    val data = le32(runs.length) ++ runs
    val out  = ValueDecoder.newBuffer(PhysicalType.BOOLEAN, 16)
    ValueDecoder.decode(
      Encoding.RLE,
      PhysicalType.BOOLEAN,
      0,
      data,
      0,
      data.length,
      5000,
      out,
      None
    )
    val b = out.asInstanceOf[wvlet.uni.cloud.parquet.column.BooleanBuffer]
    b.size shouldBe 5000
    (0 until 5000).forall(i => b.values(i) == (i < 3000)) shouldBe true
  }

  test("any declared page count reads under a small budget or fails with ParquetException") {
    // The budget bounds every allocation: a count the bytes can't back never sizes a buffer
    val budget = ParquetReadOptions.default.withMaxDecodedBytes(1024 * 1024)
    forAll(Gen.chooseNum(0, Int.MaxValue), Gen.oneOf(true, false), Gen.chooseNum(0, 64)) {
      (n: Int, nulls: Boolean, valueBytes: Int) =>
        try
          val rows = Parquet.readRows(optLongPage(n, nulls, valueBytes), budget)
          rows.size shouldBe n
        catch
          case e: ParquetException =>
    }
  }

  test("decodePlain grows its buffer by the bytes it reads, never by the declared count") {
    forAll(
      Gen.oneOf(PhysicalType.values.toSeq),
      Gen.chooseNum(0, Int.MaxValue),
      Gen.chooseNum(0, 64)
    ) { (tpe: PhysicalType, n: Int, len: Int) =>
      val out = ValueDecoder.newBuffer(tpe, 16)
      try
        ValueDecoder.decodePlain(tpe, 4, new Array[Byte](len), 0, len, n, out)
      catch
        case e: ParquetException =>
      // Doubling may round up to twice the 8 values per byte of PLAIN booleans
      (out.capacity <= 16 * len + 16) shouldBe true
    }
  }

end MalformedPageTest
