package wvlet.uni.cloud.parquet

import wvlet.uni.io.FileSystemInit
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.test.UniTest

/**
  * `dictionaryCodes` and `dictionaryEntries`: gathering each row's entry by its code gives the
  * row's bytes, with and without `dictionaryCodesOnly`
  */
class DictionaryAccessTest extends UniTest:
  FileSystemInit.init()

  private val rows = (0 until 5000).map { i =>
    CodeRow(
      i.toLong,
      i % 10,
      Option.when(i % 7 != 0)(Seq("A", "N", "R")(i % 3)),
      // Distinct enough that the dictionary overflows and later pages are PLAIN
      s"name-${i}"
    )
  }

  private val dictFile = Parquet.writeBytes(rows)
  private val fallback = Parquet.writeBytes(
    rows,
    ParquetWriteOptions.default.withDictionaryPageSize(4096).withPageSize(256)
  )

  private def read(file: Array[Byte], options: ParquetReadOptions): Seq[ColumnBatch] =
    val in = Parquet.open(file)
    try in.readBatches(options).toList
    finally in.close()

  private def utf8(data: Array[Byte], from: Int, until: Int): String = String(
    data,
    from,
    until - from,
    java.nio.charset.StandardCharsets.UTF_8
  )

  /** Each row's value rebuilt from the codes and entries, or from its own bytes; counts by kind */
  private def gather(c: BinaryColumn): (Seq[String], Int, Int) =
    val codes   = c.dictionaryCodes
    val entries = c.dictionaryEntries
    codes.length shouldBe c.size
    entries.size shouldBe c.dictionarySize
    entries.hasNulls shouldBe false
    var coded  = 0
    var plain  = 0
    val values = (0 until c.size).map { i =>
      val k = codes(i)
      k shouldBe c.dictionaryIndex(i)
      if c.isNull(i) then
        k shouldBe -1
        null
      else if k >= 0 then
        coded += 1
        utf8(entries.data, entries.offsets(k), entries.offsets(k + 1))
      else
        plain += 1
        utf8(c.data, c.offsets(i), c.offsets(i + 1))
    }
    (values, coded, plain)

  private def expected(c: BinaryColumn): Seq[String] = (0 until c.size).map(i =>
    if c.isNull(i) then
      null
    else
      c.getString(i)
  )

  private val modes = Seq(
    "full rows"  -> ParquetReadOptions.default,
    "codes only" -> ParquetReadOptions.default.withDictionaryCodesOnly("flag", "name")
  )

  for (mode, opts) <- modes do
    test(s"gather dictionary entries by code, with nulls, from ${mode}") {
      val bs   = read(dictFile, opts)
      val flag = bs.head.column("flag").asInstanceOf[BinaryColumn]
      flag.dictionarySize shouldBe 3
      if opts.dictionaryCodesOnly.nonEmpty then
        // Coded rows keep no bytes of their own
        flag.offsets(flag.size) shouldBe 0
      flag.dictionaryEntries.getString(flag.dictionaryCodes(1)) shouldBe "N"
      for b <- bs do
        val c                      = b.column("flag").asInstanceOf[BinaryColumn]
        val (values, coded, plain) = gather(c)
        values shouldBe expected(c)
        plain shouldBe 0
        coded shouldBe (0 until c.size).count(!c.isNull(_))
    }

    test(s"gather codes after the dictionary falls back to PLAIN mid-chunk, from ${mode}") {
      for batchSize <- Seq(7, 1000, 5000) do
        val bs         = read(fallback, opts.withBatchSize(batchSize))
        var totalCoded = 0
        var totalPlain = 0
        var mixed      = false
        for b <- bs do
          val c = b.column("name").asInstanceOf[BinaryColumn]
          if c.dictionaryCodes == null then
            c.dictionaryEntries shouldBe null
            // A batch with no dictionary rows: every value is in `data`
            totalPlain += c.size
          else
            val (values, coded, plain) = gather(c)
            values shouldBe expected(c)
            totalCoded += coded
            totalPlain += plain
            mixed ||= coded > 0 && plain > 0
        (totalCoded > 0) shouldBe true
        (totalPlain > 0) shouldBe true
        totalCoded + totalPlain shouldBe rows.size
        if batchSize == 5000 then
          // One batch holds rows of both the dictionary pages and the PLAIN pages
          mixed shouldBe true
    }

  end for

  test("return no codes or entries for a column without a dictionary") {
    val schema = ParquetSchema.builder().optional("s", ParquetType.STRING).build()
    val c      = BinaryColumn(schema.fields(0), Array(0, 1), "a".getBytes, null)
    c.dictionaryCodes shouldBe null
    c.dictionaryEntries shouldBe null
    c.dictionarySize shouldBe 0
  }

  test("read an empty file and an all-null column") {
    read(Parquet.writeBytes(Seq.empty[CodeRow]), modes(1)._2).map(_.numRows).sum shouldBe 0
    val nulls = rows.take(100).map(_.copy(flag = None))
    for (_, opts) <- modes do
      for b <- read(Parquet.writeBytes(nulls), opts) do
        val c = b.column("flag").asInstanceOf[BinaryColumn]
        (0 until c.size).forall(c.isNull) shouldBe true
        if c.dictionaryCodes != null then
          c.dictionaryCodes.forall(_ == -1) shouldBe true
  }

end DictionaryAccessTest
