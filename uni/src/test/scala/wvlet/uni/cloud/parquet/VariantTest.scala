package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.io.FileSystemInit
import wvlet.uni.msgpack.spi.MessagePack
import wvlet.uni.test.UniTest
import wvlet.uni.util.CollisionSafeMapTest
import wvlet.uni.weaver.codec.AnyWeaver

object VariantTest:
  // The unshredded group of a DuckDB file
  private lazy val group: ParquetField.Group =
    val f = Parquet.open(TestFiles.bytes("duckdb/variant_types.parquet"))
    try
      f.schema
        .field("v")
        .collect { case g: ParquetField.Group =>
          g
        }
        .get
    finally f.close()

  private def column(name: String, values: Seq[Array[Byte]]): BinaryColumn =
    val field =
      group
        .children
        .collectFirst {
          case p: ParquetField.Primitive if p.name == name =>
            p
        }
        .get
    BinaryColumn(field, values.scanLeft(0)(_ + _.length).toArray, values.toArray.flatten, null)

  /** A VARIANT column with these (metadata, value) rows */
  def variantColumn(rows: (Array[Byte], Array[Byte])*): StructColumn = StructColumn(
    group,
    rows.size,
    IndexedSeq(column("metadata", rows.map(_._1)), column("value", rows.map(_._2))),
    null
  )

  def decodeFirst(rows: (Array[Byte], Array[Byte])*): Any = Variant.decode(variantColumn(rows*), 0)

  def bytes(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray

  val noNames: Array[Byte] = bytes(1, 0, 0)

  /** Null inside n objects of one field, the first name */
  def nestedObjects(n: Int): Array[Byte] =
    val out = new Array[Byte](11 * n + 1)
    for i <- 0 until n do
      val p    = i * 11
      val size = out.length - p - 11
      // An object of one field, with a 1-byte id and 4-byte offsets
      out(p) = 0x0e
      out(p + 1) = 1
      for k <- 0 until 4 do
        out(p + 7 + k) = (size >>> (8 * k)).toByte
    out

  /** Null inside n arrays */
  def nested(n: Int): Array[Byte] =
    val out = new Array[Byte](10 * n + 1)
    for i <- 0 until n do
      val p    = i * 10
      val size = out.length - p - 10
      // An array of one element, with 4-byte offsets
      out(p) = 0x0f
      out(p + 1) = 1
      for k <- 0 until 4 do
        out(p + 6 + k) = (size >>> (8 * k)).toByte
    out

  /** (metadata, value) of an object with these fields, all null, using 4-byte ids and offsets */
  def nullFields(names: Seq[String]): (Array[Byte], Array[Byte]) =
    val meta  = java.io.ByteArrayOutputStream()
    val value = java.io.ByteArrayOutputStream()

    def int(out: java.io.ByteArrayOutputStream, v: Int): Unit =
      for k <- 0 until 4 do
        out.write(v >>> (8 * k))

    meta.write(0xc1)
    int(meta, names.size)
    names.scanLeft(0)(_ + _.length).foreach(int(meta, _))
    names.foreach(n => meta.write(n.getBytes("UTF-8")))
    value.write(0x7e)
    int(value, names.size)
    names.indices.foreach(int(value, _))
    (0 to names.size).foreach(int(value, _))
    names.foreach(_ => value.write(0))
    (meta.toByteArray, value.toByteArray)

end VariantTest

/** Corrupt and hostile VARIANT values */
class VariantTest extends UniTest:
  import VariantTest.*
  FileSystemInit.init()

  private def rejects(value: Array[Byte], metadata: Array[Byte] = noNames): String =
    intercept[ParquetException](decodeFirst(metadata -> value)).getMessage

  private def depth(v: Any): Int =
    var d = 0
    var x = v
    while x != null do
      x =
        x match
          case s: Seq[?] =>
            s.head
          case m: Map[?, ?] =>
            m.head._2
          case other =>
            fail(s"unexpected ${other}")
      d += 1
    d

  test("decode objects whose names share a hash code in linear time") {
    // Takes over 10 seconds on every platform when each pair of names is compared
    val names = (0 until 30000).map(CollisionSafeMapTest.colliding)
    decodeFirst(nullFields(names)) shouldMatch { case m: Map[?, ?] =>
      m.keys.toSeq shouldBe names
      m.filter(_ => true).size shouldBe names.size
      m.partition(_ => true)._1.size shouldBe names.size
    }
  }

  test("keep the field order of objects") {
    val names = (0 until 100).map(i => s"k${99 - i}")
    decodeFirst(nullFields(names)) shouldMatch { case m: Map[?, ?] =>
      m.keys.toSeq shouldBe names
    }
  }

  test("decode values nested up to the depth limit, which consumers can process") {
    for (names, value) <- Seq(
        noNames                -> nested(Variant.MaxDepth),
        bytes(1, 1, 0, 1, 'a') -> nestedObjects(Variant.MaxDepth)
      )
    do
      val column = variantColumn(names -> value)
      val v      = Variant.decode(column, 0)
      depth(v) shouldBe Variant.MaxDepth
      val json = ParquetJson.toJSON(v).toJSON
      json shouldBe AnyWeaver.default.toJson(v)
      depth(AnyWeaver.default.fromJson(json)) shouldBe Variant.MaxDepth
      val packer = MessagePack.newPacker()
      RowPacker(binaryAsString = false).pack(packer, column, 0)
      depth(AnyWeaver.default.unweave(packer.toByteArray)) shouldBe Variant.MaxDepth
      v.toString.nonEmpty shouldBe true
      (v == Variant.decode(column, 0)) shouldBe true
      (v.hashCode == Variant.decode(column, 0).hashCode) shouldBe true
  }

  test("an object behaves as an ordered map") {
    val names = (0 until 5).map(i => s"k${9 - i}")
    decodeFirst(nullFields(names)) shouldMatch { case m: Map[?, ?] =>
      val o       = m.asInstanceOf[Map[String, Any]]
      val entries = names.map(_ -> null)
      (o == entries.toMap) shouldBe true
      (entries.toMap == o) shouldBe true
      o.hashCode shouldBe entries.toMap.hashCode
      o.updated("a", 1).toSeq shouldBe entries :+ ("a" -> 1)
      o.removed("k8").toSeq shouldBe entries.filter(_._1 != "k8")
      o.filter((k, _) => k != "k8").toSeq shouldBe entries.filter(_._1 != "k8")
      o.map((k, v) => k -> 1).toSeq shouldBe names.map(_ -> 1)
      o.toString shouldBe names.map(n => s"${n} -> null").mkString("Map(", ", ", ")")
    }
  }

  test("reject values nested past the depth limit") {
    for n <- Seq(Variant.MaxDepth + 1, 10000, 100000) do
      rejects(nested(n)) shouldContain "500 levels"
      rejects(nestedObjects(n), bytes(1, 1, 0, 1, 'a')) shouldContain "500 levels"
  }

  test("count binary levels inside shredded ones") {
    val f = Parquet.open(TestFiles.bytes("duckdb/variant_array.parquet"))
    val v =
      try f.readBatches().next().column("v")
      finally f.close()
    // Put a nested binary value in the first element of the shredded array of row 0
    def withElement(n: Int): Any =
      v match
        case s: StructColumn =>
          val list =
            s.child("typed_value")
              .collect { case l: ListColumn =>
                l
              }
              .get
          val element =
            list.elements match
              case e: StructColumn =>
                e
              case other =>
                fail(s"unexpected ${other}")
          val value = column("value", nested(n) +: Seq.fill(element.size - 1)(bytes(0)))
          val e     = StructColumn(element.field, element.size, IndexedSeq(value), null)
          val l     = ListColumn(list.field, list.offsets, e, null)
          val meta  = s.child("metadata").get
          Variant.decode(StructColumn(s.field, s.size, IndexedSeq(meta, l), null), 0)
        case other =>
          fail(s"unexpected ${other}")
    depth(withElement(Variant.MaxDepth - 1)) shouldBe Variant.MaxDepth
    intercept[ParquetException](withElement(Variant.MaxDepth)).getMessage shouldContain "500 levels"
  }

  test("reject children that share bytes, whose decoding would grow exponentially") {
    // 100 arrays of two elements, both the next array: 2^100 values in 501 bytes
    val shared = Array.fill(100)(bytes(3, 2, 0, 0, 0)).flatten ++ bytes(0)
    rejects(shared) shouldContain "overlap"
    // 1000 elements, all the same 10000-byte string
    val offsets = Array.fill(1000 * 2 + 2)(0.toByte)
    val string  = bytes(16 << 2, 0x10, 0x27, 0, 0) ++ new Array[Byte](10000)
    rejects(bytes(0x17, 0xe8, 3, 0, 0) ++ offsets ++ string) shouldContain "overlap"
    // Children may be in any order as long as they don't overlap
    decodeFirst(noNames -> bytes(3, 2, 2, 0, 4, 3 << 2, 7, 3 << 2, 8)) shouldBe Seq(8, 7)
  }

  test("reject dictionaries whose names share bytes") {
    // Names 0 and 2 are both "ab"
    val m = bytes(1, 3, 0, 2, 0, 2) ++ "ab".getBytes("UTF-8")
    val v = bytes(2, 2, 0, 2, 0, 1, 2, 0, 0)
    rejects(v, m) shouldContain "field names overlap"
  }

  test("reject values that reach into the next row") {
    val next = "SECRET".getBytes("UTF-8")
    val cut  = Seq(
      bytes((5 << 2) | 1), // a short string of 5 bytes
      bytes(16 << 2, 5, 0, 0, 0),
      bytes(15 << 2, 5, 0, 0, 0),
      bytes(16 << 2, 1), // its length is cut
      bytes(6 << 2, 1),
      bytes(3, 1, 0),
      bytes(3, 1, 0, 1),
      bytes(2, 1, 0, 0, 1),
      Array.emptyByteArray
    )
    val names = bytes(1, 1, 0, 1, 'a')
    for c <- cut do
      intercept[ParquetException](decodeFirst(names -> c, names -> next))
    // Every primitive, one byte short
    val sizes =
      Map(3 -> 1, 4 -> 2, 5 -> 4, 6 -> 8, 7 -> 8, 8 -> 5, 9 -> 9, 10 -> 17, 11 -> 4) ++
        Map(12 -> 8, 13 -> 8, 14 -> 4, 17 -> 8, 18 -> 8, 19 -> 8, 20 -> 16)
    for (id, n) <- sizes do
      val value = bytes(id << 2) ++ new Array[Byte](n)
      decodeFirst(names -> value)
      intercept[ParquetException](
        decodeFirst(names -> value.dropRight(1), names -> new Array[Byte](32))
      )
  }

  test("reject a TIME that wraps into the valid range") {
    // Primitive 17 is micros in a day; 2^61 micros wrap to 0 ns
    rejects(bytes(17 << 2, 0, 0, 0, 0, 0, 0, 0, 0x20)) shouldContain "outside one day"
  }

  test("reject metadata that reaches into the next row") {
    val value = bytes(2, 1, 0, 0, 1, 0)
    decodeFirst(bytes(1, 1, 0, 1, 'a') -> value) shouldBe Map("a" -> null)
    for cut <- Seq(
        Array.emptyByteArray,
        bytes(1),
        bytes(1, 1),
        bytes(1, 1, 0),
        bytes(1, 1, 0, 1),
        bytes(0x41, 1), // 2-byte offsets
        bytes(1, 1, 0, 2, 'a'),
        bytes(1, 1, 2, 1, 'a') // a name that ends before it starts
      )
    do
      intercept[ParquetException](
        decodeFirst(cut -> value, bytes(1, 1, 0, 1, 'a', 'b', 'c') -> value)
      )
  }

  test("reject counts and sizes far beyond the value") {
    val max  = Seq(0xff, 0xff, 0xff, 0x7f)
    val neg  = Seq(0xff, 0xff, 0xff, 0xff)
    val huge = Seq(0, 0xe1, 0xf5, 5) // 100 million
    for n <- Seq(max, neg, huge, Seq(0, 0, 0, 0x40), Seq(0, 0, 0, 0x80)) do
      for header <- Seq(0x13, 0x1f, 0x42, 0x7e, 15 << 2, 16 << 2) do
        rejects(bytes((header +: n)*) ++ new Array[Byte](16)) shouldContain "overruns"
      rejects(bytes(0), bytes((0xc1 +: n)*) ++ new Array[Byte](16)) shouldContain "overruns"
    // A child offset past an Int
    rejects(bytes((Seq(0x0f, 1, 0, 0, 0, 0x80) ++ neg)*)) shouldContain "offset"
  }

  test("reject the malformed values of apache/parquet-testing") {
    for name <- Seq(
        "duplicate_field_offsets",
        "field_id_out_of_range",
        "int_overflow_in_bounds_check",
        "malformed_child_inside_well_formed_parent",
        "negative_dictionary_size",
        "out_of_range_child_offset",
        "out_of_range_dictionary_size",
        "out_of_range_element_count",
        "over_deep_nested_children",
        "oversized_primitive_size",
        "short_string_length_exceeds_buffer",
        "truncated_primitive_size",
        "unknown_primitive_type",
        "variant_version_2_header"
      )
    do
      // The columns have no VARIANT annotation, so the reader returns their bytes
      val f   = Parquet.open(TestFiles.bytes(s"apache/bad_variants/${name}.parquet"))
      val row =
        try f.readRows().next()
        finally f.close()
      (row("metadata"), row("value")) shouldMatch { case (m: Array[Byte], v: Array[Byte]) =>
        intercept[ParquetException](decodeFirst(m -> v))
      }
  }

  private def readShredded(name: String): Any =
    val f = Parquet.open(TestFiles.bytes(s"apache/shredded_variant/${name}.parquet"))
    try f.readRows().next()("var")
    finally f.close()

  test("reject a value next to a typed_value that isn't an object") {
    for name <- Seq("case-040", "case-042") do
      intercept[ParquetException](readShredded(name)).getMessage shouldContain
        "both a value and a typed_value"
    for name <- Seq("case-087", "case-128") do
      intercept[ParquetException](readShredded(name)).getMessage shouldContain "isn't an object"
  }

  test("read shredded values that the spec lets readers accept") {
    for name <- Seq("041", "043", "084", "125", "131", "132", "138") do
      (readShredded(s"case-${name}-INVALID") != null) shouldBe true
    // Unsupported shredded types, but the rows hold only nulls
    for name <- Seq("127", "137") do
      readShredded(s"case-${name}") shouldBe null
  }

  test("decode empty objects and arrays, with or without their final offset") {
    decodeFirst(noNames -> bytes(2, 0)) shouldBe Map.empty
    decodeFirst(noNames -> bytes(2, 0, 0)) shouldBe Map.empty
    decodeFirst(noNames -> bytes(3, 0, 0)) shouldBe Nil
  }

end VariantTest
