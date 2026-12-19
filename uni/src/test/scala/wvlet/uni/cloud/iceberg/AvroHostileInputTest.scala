package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.io.codec.ByteBuf
import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

import java.nio.charset.StandardCharsets

/**
  * Avro files from an untrusted bucket: declared counts, recursive schemas, and deep nesting fail
  * with ParquetException instead of spinning, exhausting memory, or overflowing the stack.
  */
class AvroHostileInputTest extends UniTest:

  private val sync = Array.tabulate[Byte](16)(i => (i * 7 + 1).toByte)

  private def zigzag(out: ByteBuf, v: Long): Unit = out.writeUnsignedVarLong((v << 1) ^ (v >> 63))

  private def str(out: ByteBuf, s: String): Unit =
    val b = s.getBytes(StandardCharsets.UTF_8)
    zigzag(out, b.length.toLong)
    out.write(b)

  /** An object container file with the null codec and the given raw blocks */
  private def container(schema: String, blocks: (Long, Array[Byte])*): Array[Byte] =
    val out = ByteBuf(256)
    out.write(Array[Byte]('O', 'b', 'j', 1))
    zigzag(out, 1)
    str(out, "avro.schema")
    str(out, schema)
    zigzag(out, 0)
    out.write(sync)
    blocks.foreach { (count, body) =>
      zigzag(out, count)
      zigzag(out, body.length.toLong)
      out.write(body)
      out.write(sync)
    }
    out.toByteArray

  private def body(f: ByteBuf => Unit): Array[Byte] =
    val b = ByteBuf(16)
    f(b)
    b.toByteArray

  private def rejects(bytes: Array[Byte], message: String): Unit =
    intercept[ParquetException](Avro.read(bytes, "t.avro")).getMessage shouldContain message

  test("a huge count of zero-width records fails fast") {
    rejects(container("\"null\"", (1L << 62, Array.emptyByteArray)), "zero-width items")
    rejects(
      container("""{"type":"record","name":"E","fields":[]}""", (1L << 62, Array.emptyByteArray)),
      "zero-width items"
    )
    rejects(
      container(
        """{"type":"fixed","name":"F","size":0}""",
        (Avro.MaxZeroWidthItems + 1, Array.emptyByteArray)
      ),
      "zero-width items"
    )
    // The budget spans all blocks of the file
    val half = Avro.MaxZeroWidthItems / 2 + 1
    rejects(
      container("\"null\"", (half, Array.emptyByteArray), (half, Array.emptyByteArray)),
      "zero-width items"
    )
  }

  test("a few zero-width records still read") {
    Avro.read(container("\"null\"", (3L, Array.emptyByteArray)), "t.avro").records shouldBe
      IndexedSeq(null, null, null)
  }

  test("a count larger than the remaining bytes fails before reading") {
    rejects(container("\"long\"", (1_000_000_000L, Array[Byte](2, 4))), "declares 1000000000 items")
    // An array block of 2^62 nulls inside one record
    val nulls = body { b =>
      zigzag(b, 1L << 62)
      zigzag(b, 0)
    }
    rejects(container("""{"type":"array","items":"null"}""", (1L, nulls)), "zero-width items")
    // An array block of longs that the bytes can't hold
    val longs = body { b =>
      zigzag(b, 1L << 40)
      zigzag(b, 0)
    }
    rejects(container("""{"type":"array","items":"long"}""", (1L, longs)), "items but only")
    // A map block of 2^40 entries; a key takes at least a byte
    rejects(container("""{"type":"map","values":"null"}""", (1L, longs)), "items but only")
    // A negative count with Long.MinValue can't be negated
    val minCount = body { b =>
      zigzag(b, Long.MinValue)
      zigzag(b, 0)
    }
    rejects(container("""{"type":"array","items":"long"}""", (1L, minCount)), "out of range")
  }

  test("a record that contains itself fails at the depth limit") {
    rejects(
      container(
        """{"type":"record","name":"R","fields":[{"name":"x","type":"R"}]}""",
        (1L, Array.emptyByteArray)
      ),
      "nests deeper than 128"
    )
  }

  test("deeply nested schemas fail before the stack overflows") {
    def deep(n: Int)   = "{\"type\":\"array\",\"items\":" * n + "\"long\"" + "}" * n
    def unions(n: Int) = "[" * n + "\"null\"" + "]" * n
    rejects(container(deep(200)), "nests deeper than 128")
    rejects(container(unions(200)), "nests deeper than 128")
    rejects(container(deep(5000)), "nest deeper than 512")
    rejects(container(unions(5000)), "nest deeper than 512")
  }

  test("a negative fixed size is rejected") {
    rejects(container("""{"type":"fixed","name":"F","size":-1}"""), "negative size")
  }

  private val listSchema =
    """{"type":"record","name":"L","fields":[{"name":"v","type":"long"},{"name":"next","type":["null","L"]}]}"""

  private def list(n: Int): Any = (1 to n).foldLeft(null: Any)((next, v) =>
    Map("v" -> v.toLong, "next" -> next)
  )

  test("recursive schemas read values within the depth limit") {
    val records = Seq(list(20))
    Avro.read(Avro.write(listSchema, Nil, records), "t.avro").records shouldBe records
    // Each list node is a record and a union: two levels
    rejects(Avro.write(listSchema, Nil, Seq(list(Avro.MaxDepth))), "nests deeper than 128")
  }

  private val recordSchema =
    """{"type":"record","name":"r","fields":[
      |{"name":"i","type":"int"},{"name":"l","type":"long"},{"name":"s","type":"string"},
      |{"name":"b","type":"boolean"},{"name":"d","type":"double"},
      |{"name":"xs","type":{"type":"array","items":"long"}},
      |{"name":"m","type":{"type":"map","values":["null","string"]}},
      |{"name":"o","type":["null","long"]}]}""".stripMargin

  private val recordGen: Gen[Map[String, Any]] =
    for
      i  <- Gen.chooseNum(Int.MinValue, Int.MaxValue)
      l  <- Gen.chooseNum(Long.MinValue, Long.MaxValue)
      s  <- Gen.asciiStr
      b  <- Gen.oneOf(true, false)
      d  <- Gen.chooseNum(-1e9, 1e9)
      xs <- Gen.listOf(Gen.chooseNum(Long.MinValue, Long.MaxValue))
      m  <- Gen.mapOf(Gen.alphaStr, Gen.option(Gen.alphaStr).map(_.orNull))
      o  <- Gen.option(Gen.chooseNum(-5L, 5L))
    yield Map(
      "i"  -> i,
      "l"  -> l,
      "s"  -> s,
      "b"  -> b,
      "d"  -> d,
      "xs" -> xs.toIndexedSeq,
      "m"  -> m,
      "o"  -> o.getOrElse(null)
    )

  test("written records read back") {
    forAll(Gen.listOf(recordGen)) { (records: List[Map[String, Any]]) =>
      Avro.read(Avro.write(recordSchema, Nil, records), "t.avro").records shouldBe records
    }
  }

  test("random bytes after a valid header fail with ParquetException only") {
    val header = container(recordSchema)
    forAll(Gen.listOf(Gen.chooseNum(-128, 127))) { (tail: List[Int]) =>
      val bytes = header ++ tail.map(_.toByte)
      try
        Avro.read(bytes, "t.avro")
      catch
        case _: ParquetException =>
    }
  }

end AvroHostileInputTest
