package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath

import java.nio.ByteBuffer
import java.nio.ByteOrder
import scala.util.Random

/**
  * Files with a column of every type the batch writer takes, in every codec, with and without a
  * dictionary, for [[WriteSampleFiles]]. The values are physical bytes whose numeric and byte
  * orders disagree. Each file has a JSON file of the values handed to the writer, so a check of the
  * files doesn't depend on Uni's reader: a value is the hex of its PLAIN bytes (without the length
  * prefix), or null.
  */
object TypeSamples:
  import LogicalType.*
  import PhysicalType.*

  val codecs: Seq[CompressionCodec] = Seq(
    CompressionCodec.UNCOMPRESSED,
    CompressionCodec.SNAPPY,
    CompressionCodec.GZIP,
    CompressionCodec.LZ4_RAW,
    CompressionCodec.ZSTD
  )

  /** A column, and its value at a row as PLAIN bytes */
  private case class Column(name: String, tpe: ParquetType.Primitive, value: Random => Array[Byte])

  private def le(size: Int)(put: ByteBuffer => Unit): Array[Byte] =
    val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    put(b)
    b.array

  private def int(v: Int): Array[Byte]   = le(4)(_.putInt(v))
  private def long(v: Long): Array[Byte] = le(8)(_.putLong(v))

  private def pick[A](r: Random, values: A*): A = values(r.nextInt(values.size))

  private def randomBytes(r: Random, len: Int): Array[Byte] =
    val b = new Array[Byte](len)
    r.nextBytes(b)
    b

  private def utf8(s: String): Array[Byte] = s.getBytes("UTF-8")

  private def text(r: Random): Array[Byte] = utf8(
    pick(r, "", "a", "é", "😀", "￮", "Z", s"t${r.nextInt(50)}", "z" * (1 + r.nextInt(64)))
  )

  /** Text that is sometimes too long to be kept as a bound */
  private def longText(r: Random): Array[Byte] =
    if r.nextInt(20) == 0 then
      utf8("😀" * 17)
    else
      text(r)

  private def point(r: Random): Array[Byte] =
    le(21) { b =>
      b.put(1.toByte)
      b.putInt(1)
      b.putDouble(r.nextInt(180) - 90)
      b.putDouble(r.nextInt(180) - 90)
    }

  private def bigInt(r: Random, bits: Int): BigInt =
    val v = BigInt(bits, r) >> r.nextInt(bits)
    if r.nextBoolean() then
      v
    else
      -v

  /** A big-endian two's complement integer, sign-extended to `len` bytes */
  private def bigEndian(v: BigInt, len: Int): Array[Byte] =
    val b   = v.toByteArray
    val pad =
      if v.signum < 0 then
        -1
      else
        0
    Array.fill(len - b.length)(pad.toByte) ++ b

  // 1.0, 5.0, 0.1, and 1.1 order differently by their little-endian bytes than by their value
  private val halves = Seq(
    0x3c00, 0x4500, 0x2e66, 0x3c66, 0xbc00, 0xc500, 0x0000, 0x8000, 0x0001, 0x8001, 0x7e00, 0xfe00
  )

  private def half(v: Int): Array[Byte] = le(2)(_.putShort(v.toShort))

  private def lt(p: PhysicalType, t: LogicalType, len: Int = 0) = ParquetType.Primitive(
    p,
    Some(t),
    len
  )

  private val columns: Seq[Column] =
    import ParquetType.{BOOLEAN as _, INT32 as _, INT64 as _, FLOAT as _, DOUBLE as _, UUID as _, *}
    Seq(
      Column("bool", ParquetType.BOOLEAN, r => Array(r.nextInt(2).toByte)),
      Column("i8", INT8, r => int(r.nextInt(256) - 128)),
      Column("i16", INT16, r => int(r.nextInt(65536) - 32768)),
      Column("i32", ParquetType.INT32, r => int(r.nextInt())),
      Column("i64", ParquetType.INT64, r => long(r.nextLong())),
      Column("u8", lt(INT32, Integer(8, false)), r => int(r.nextInt(256))),
      Column("u16", lt(INT32, Integer(16, false)), r => int(r.nextInt(65536))),
      Column("u32", lt(INT32, Integer(32, false)), r => int(r.nextInt())),
      Column("u64", lt(INT64, Integer(64, false)), r => long(r.nextLong())),
      Column(
        "f32",
        ParquetType.FLOAT,
        r =>
          le(4)(
            _.putFloat(
              pick(r, 0f, -0f, Float.NaN, r.nextGaussian().toFloat, Float.MinPositiveValue)
            )
          )
      ),
      Column(
        "f64",
        ParquetType.DOUBLE,
        r => le(8)(_.putDouble(pick(r, 0.0, -0.0, Double.NaN, r.nextGaussian())))
      ),
      Column("f16", lt(FIXED_LEN_BYTE_ARRAY, Float16, 2), r => half(pick(r, halves*))),
      Column("date", DATE, r => int(r.nextInt(80000) - 40000)),
      Column("time_ms", TIME_MILLIS, r => int(r.nextInt(86400000))),
      Column("time_us", TIME_MICROS, r => long(r.nextInt(86400) * 1000000L + 1)),
      Column("time_ns", TIME_NANOS, r => long(r.nextInt(86400) * 1000000000L + 1)),
      Column("ts_ms", TIMESTAMP_MILLIS, r => long(r.nextInt() * 1000L + 1)),
      Column("ts_us", TIMESTAMP_MICROS, r => long(r.nextInt() * 1000000L + 1)),
      Column("ts_ns", TIMESTAMP_NANOS, r => long(r.nextInt() * 1000000000L + 1)),
      Column("ts_local", lt(INT64, Timestamp(false, TimeUnit.MICROS)), r => long(r.nextInt())),
      Column("dec9", decimal(9, 2), r => int(r.nextInt(1999999999) - 999999999)),
      Column("dec18", decimal(18, 4), r => long(bigInt(r, 59).toLong)),
      Column("dec38", decimal(38, 10), r => bigEndian(bigInt(r, 120), 16)),
      Column("dec_bytes", lt(BYTE_ARRAY, Decimal(10, 38)), r => bigInt(r, 120).toByteArray),
      Column("str", STRING, text),
      Column("long_str", STRING, longText),
      Column("enum", ENUM, text),
      Column("json", JSON, r => utf8(s"{\"a\":${r.nextInt(100)}}")),
      Column("bin", BINARY, r => randomBytes(r, r.nextInt(8))),
      Column("fixed", fixed(5), r => randomBytes(r, 5)),
      Column("uuid", ParquetType.UUID, r => randomBytes(r, 16)),
      // No defined order
      Column(
        "ts_flba12",
        lt(FIXED_LEN_BYTE_ARRAY, Timestamp(true, TimeUnit.NANOS), 12),
        r =>
          le(12) { b =>
            // A 96-bit integer that fits 64 bits, as pyarrow reads no other
            val v = r.nextLong()
            b.putLong(v)
            b.putInt((v >> 63).toInt)
          }
      ),
      Column(
        "interval",
        lt(FIXED_LEN_BYTE_ARRAY, Interval, 12),
        r =>
          le(12) { b =>
            b.putInt(r.nextInt(1000))
            b.putInt(r.nextInt(1000))
            b.putInt(r.nextInt(1000))
          }
      ),
      Column("geom", lt(BYTE_ARRAY, Geometry(None)), point),
      Column("geog", lt(BYTE_ARRAY, Geography(None, None)), point)
    )

  end columns

  private val schema: ParquetSchema =
    val b =
      columns.foldLeft(ParquetSchema.builder("types").required("id", ParquetType.INT64))((b, c) =>
        b.optional(c.name, c.tpe)
      )
    b.optional(
        "list_f16",
        ParquetType.list(lt(FIXED_LEN_BYTE_ARRAY, Float16, 2), optionalElements = true)
      )
      .optional("variant", ParquetType.VariantGroup)
      .build()

  private type Value = Option[Array[Byte]]

  private def leaf(field: ParquetField, values: IndexedSeq[Value]): ColumnVector =
    val nulls                   = values.map(_.isEmpty).toArray
    def buf(i: Int): ByteBuffer = ByteBuffer
      .wrap(values(i).getOrElse(new Array[Byte](8)))
      .order(ByteOrder.LITTLE_ENDIAN)
    val n = values.size
    field.asInstanceOf[ParquetField.Primitive].physicalType match
      case BOOLEAN =>
        BooleanColumn(field, Array.tabulate(n)(buf(_).get(0) == 1), nulls)
      case INT32 =>
        IntColumn(field, Array.tabulate(n)(buf(_).getInt), nulls)
      case INT64 =>
        LongColumn(field, Array.tabulate(n)(buf(_).getLong), nulls)
      case FLOAT =>
        FloatColumn(field, Array.tabulate(n)(buf(_).getFloat), nulls)
      case DOUBLE =>
        DoubleColumn(field, Array.tabulate(n)(buf(_).getDouble), nulls)
      case _ =>
        val bytes = values.map(_.getOrElse(Array.emptyByteArray))
        BinaryColumn(field, bytes.scanLeft(0)(_ + _.length).toArray, bytes.flatten.toArray, nulls)

  private def json(v: Value): String = v
    .map(_.map(x => f"${x & 0xff}%02x").mkString("\"", "", "\""))
    .getOrElse("null")

  private def array(values: Seq[String]): String = values.mkString("[", ",", "]")

  /** The rows as one batch, and as a JSON object of the values of each column */
  private def rows(n: Int): (ColumnBatch, String) =
    val r       = Random(42)
    val vectors = IndexedSeq.newBuilder[ColumnVector]
    val out     = Seq.newBuilder[String]
    def add(name: String, v: ColumnVector, values: Seq[String]): Unit =
      vectors += v
      out += s"\"${name}\":${array(values)}"

    val ids = (0 until n).map(i => Option(long(i)))
    add("id", leaf(schema.field("id").get, ids), ids.map(json))
    columns.foreach { c =>
      val values = (0 until n).map(i => Option.when(i % 7 != 3)(c.value(r)))
      add(c.name, leaf(schema.field(c.name).get, values), values.map(json))
    }

    // Null and empty lists, and null elements
    val lists = (0 until n).map(i =>
      Option.when(i % 5 != 4)(
        IndexedSeq.fill(i % 4)(Option.when(r.nextInt(4) != 0)(half(pick(r, halves*))))
      )
    )
    val listField = schema.field("list_f16").get
    val elements  = lists.flatMap(_.getOrElse(IndexedSeq.empty))
    add(
      "list_f16",
      ListColumn(
        listField,
        lists.scanLeft(0)(_ + _.map(_.size).getOrElse(0)).toArray,
        leaf(schema.columns.find(_.path.startsWith(Seq("list_f16"))).get, elements),
        lists.map(_.isEmpty).toArray
      ),
      lists.map(_.map(l => array(l.map(json))).getOrElse("null"))
    )

    // Variants that hold an INT8, with empty metadata
    val variants = (0 until n).map(i =>
      Option.when(i % 6 != 5)((Array[Byte](1, 0, 0), Array(0x0c.toByte, r.nextInt(256).toByte)))
    )
    val variantField = schema.field("variant").get.asInstanceOf[ParquetField.Group]
    add(
      "variant",
      StructColumn(
        variantField,
        n,
        IndexedSeq(
          leaf(variantField.field("metadata").get, variants.map(_.map(_._1))),
          leaf(variantField.field("value").get, variants.map(_.map(_._2)))
        ),
        variants.map(_.isEmpty).toArray
      ),
      variants.map(
        _.map((m, v) => s"{\"metadata\":${json(Some(m))},\"value\":${json(Some(v))}}")
          .getOrElse("null")
      )
    )
    (ColumnBatch(n, vectors.result()), out.result().mkString("{", ",\n", "}\n"))

  end rows

  def write(dir: IOPath): Unit =
    def writeFile(name: String, batch: ColumnBatch, schema: ParquetSchema, o: ParquetWriteOptions) =
      val w = Parquet.newBatchWriter((dir / name).toString, schema, o)
      try w.write(batch)
      finally w.close()

    def writeSet(prefix: String, n: Int, options: ParquetWriteOptions): Unit =
      val (batch, values) = rows(n)
      FileSystem.writeString(dir / s"${prefix}.json", values)
      for
        codec <- codecs
        dict  <- Seq(true, false)
      do
        val o = options.withCompression(codec)
        writeFile(
          s"${prefix}-${codec.toString.toLowerCase}-${
              if dict then
                "dict"
              else
                "nodict"
            }.parquet",
          batch,
          schema,
          if dict then
            o
          else
            o.noDictionary()
        )

    writeSet(
      "types",
      2000,
      ParquetWriteOptions.default.withPageSize(512).withRowGroupSize(64 * 1024)
    )
    // Row groups of 16 rows and then of one, whose values are all null, NaN, or zero
    writeSet("single", 80, ParquetWriteOptions.default.withRowGroupSize(1))

    // DuckDB can't open a file with a BSON column, so it isn't among the types
    val bson  = ParquetSchema.builder("t").optional("bson", lt(BYTE_ARRAY, Bson)).build()
    val r     = Random(7)
    val bsons = (0 until 100).map(i => Option.when(i % 7 != 3)(randomBytes(r, 5)))
    FileSystem.writeString(dir / "bson.json", s"{\"bson\":${array(bsons.map(json))}}\n")
    writeFile(
      "bson-snappy-dict.parquet",
      ColumnBatch(bsons.size, IndexedSeq(leaf(bson.field("bson").get, bsons))),
      bson,
      ParquetWriteOptions.default
    )

    // Where the byte order says max = 1.1, so a reader that trusts it finds no 5.0
    val x = ParquetSchema.builder("t").required("x", lt(FIXED_LEN_BYTE_ARRAY, Float16, 2)).build()
    val values = halves.take(4).map(v => Option(half(v))).toIndexedSeq
    writeFile(
      "float16.parquet",
      ColumnBatch(4, IndexedSeq(leaf(x.field("x").get, values))),
      x,
      ParquetWriteOptions.default
    )

  end write

end TypeSamples
