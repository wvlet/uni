package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.format.Encoding
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.codec.Bytes
import wvlet.uni.test.UniTest

/**
  * Fuzz the column chunk of a valid file under a small decode budget. Mutations of a page's value
  * count, level runs, and encodings must fail with [[ParquetException]] quickly: no count may size
  * an allocation that the budget or the page's bytes don't allow.
  */
class ParquetBudgetFuzzTest extends UniTest:
  import HostileInput.*
  FileSystemInit.init()

  override protected def fuzzConfig = super
    .fuzzConfig
    .withIterations(
      if isScalaNative then
        200
      else
        2000
    )
    .withCorpusDir("uni/src/test/resources/fuzz")
    .withMaxLength(8192)
    .withSlowInputMillis(2000)
    .withExpectedCases { case _: ParquetException =>
    }

  private val budget = ParquetReadOptions.default.withMaxDecodedBytes(4 * 1024 * 1024)

  private lazy val templates = IndexedSeq(optLongFile, strFile, optBoolFile, listFile)

  private def le64(v: Long): Array[Byte] = Array.tabulate(8)(i => (v >>> (8 * i)).toByte)

  /**
    * Input: a template selector, the row count and the chunk's value count as 8 bytes each, then
    * the column chunk
    */
  private def input(
      template: Int,
      numRows: Long,
      chunk: Array[Byte],
      numValues: Option[Long] = None
  ): Array[Byte] =
    Array(template.toByte) ++ le64(numRows) ++ le64(numValues.getOrElse(numRows)) ++ chunk

  private def seeds: Seq[Array[Byte]] =
    val n = 1000
    Seq(
      input(0, 3, dataPage(3, Encoding.PLAIN, levels(rleRun(3, 1)) ++ new Array[Byte](24))),
      input(0, n, dataPage(n, Encoding.PLAIN, levels(rleRun(n, 0)))),
      input(
        0,
        Int.MaxValue - 10,
        dataPage(
          Int.MaxValue - 10,
          Encoding.PLAIN,
          levels(rleRun(Int.MaxValue - 10, 1)) ++ new Array[Byte](8)
        )
      ),
      input(1, 300, dataPage(300, Encoding.DELTA_BYTE_ARRAY, prefixBomb(300, 5))),
      input(1, n, dataPage(n, Encoding.DELTA_BYTE_ARRAY, prefixBomb(n, 512))),
      input(
        1,
        2,
        dictionaryPage(1, le32(1) :+ 'a'.toByte) ++
          dataPage(2, Encoding.RLE_DICTIONARY, Array[Byte](1) ++ rleRun(2, 0))
      ),
      input(2, n, dataPage(n, Encoding.RLE, levels(rleRun(n, 1)) ++ levels(rleRun(n, 1)))),
      // Lists of null elements, a row per page: cheap levels that Assembly expands
      input(3, 4, Array.fill(4)(nullElementsPage(n)).flatten, Some(4L * n)),
      input(3, 4, Array.fill(4)(nullElementsPage(1 << 20)).flatten, Some(4L << 20))
    )

  test("the seeds read without errors or fail with ParquetException") {
    seeds.foreach { s =>
      try
        read(s)
      catch
        case e: ParquetException =>
    }
  }

  private def read(bytes: Array[Byte]): Unit =
    if bytes.length > 17 then
      val template  = templates((bytes(0) & 0xff) % templates.size)
      val numRows   = Bytes.longLE(bytes, 1) & Long.MaxValue
      val numValues = Bytes.longLE(bytes, 9) & Long.MaxValue
      val chunk     = bytes.drop(17)
      val file = withChunk(template, numRows, chunk, dictionary = true, numValues = Some(numValues))
      Parquet.readRows(file, budget).foreach(_ => ())

  test("crafted column chunks fail within the decode budget") {
    fuzz("parquet-decode-budget").withSeedBytes(seeds*) { bytes =>
      read(bytes)
    }
  }

end ParquetBudgetFuzzTest
