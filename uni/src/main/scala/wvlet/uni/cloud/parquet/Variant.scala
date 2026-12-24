package wvlet.uni.cloud.parquet

import wvlet.uni.util.CollisionSafeMap
import wvlet.uni.io.codec.Bytes
import wvlet.uni.cloud.parquet.ColumnVector.*

import java.nio.charset.StandardCharsets.UTF_8
import java.time.LocalDate

/**
  * Decodes VARIANT values, as the Parquet Variant encoding and shredding specs define them, into
  * Scala values: null, Boolean, Int (for 8-, 16-, and 32-bit integers), Long, Float, Double,
  * BigDecimal, String, Array[Byte], LocalDate, LocalTime, Instant (for timestamps with and without
  * a zone), UUID, `Map[String, Any]` for objects (fields in name order), and `Seq[Any]` for arrays.
  *
  * A VARIANT group has a `metadata` binary (the field-name dictionary), a `value` binary, and, when
  * shredded, a `typed_value` column. A non-null `typed_value` holds the value in a Parquet type: a
  * primitive, a LIST of `{value, typed_value}` elements, or a group of `{value, typed_value}`
  * fields. A shredded object's `value` holds the fields that aren't shredded.
  *
  * Files are untrusted, so a corrupt value fails with [[ParquetException]]: every read is checked
  * against the value's own bytes, nesting is limited to [[MaxDepth]], and the time and memory a
  * value takes to decode are bounded by its length.
  */
private[parquet] object Variant:

  /**
    * Objects and arrays may nest this deep, shredded and binary levels together. The spec has no
    * limit; parquet-java's JSON parser and the apache/parquet-testing corpus use this one. Decoding
    * overflows the default stack at about 2,000 levels on Node.js, and later on the JVM and Native.
    */
  private[parquet] val MaxDepth = 500

  // Marks an object field that a row doesn't have
  private object Missing

  /** Row i of a non-null VARIANT group */
  def decode(s: StructColumn, i: Int): Any =
    val meta =
      s.child("metadata") match
        case Some(b: BinaryColumn) if !b.isNull(i) =>
          metadata(s, b, i)
        case _ =>
          throw ParquetException.corrupt(s"VARIANT column ${s.field.pathString} has no metadata")
    shredded(meta, s, i, 0) match
      case Missing =>
        null
      case v =>
        v

  /**
    * Row i's field-name dictionary. Rows decoded from the same dictionary entry of the metadata
    * column share one parsed dictionary, and so its decoded names.
    */
  private def metadata(s: StructColumn, b: BinaryColumn, i: Int): Metadata =
    val k = b.dictionaryIndex(i)
    if k < 0 then
      Metadata(b.data, b.offsets(i), b.length(i))
    else
      var cache = s.variantMetadata
      if cache == null || cache.length != b.dictionarySize then
        cache = new Array[AnyRef](b.dictionarySize)
        s.variantMetadata = cache
      cache(k) match
        case m: Metadata =>
          m
        case _ =>
          val m = Metadata(b.data, b.offsets(i), b.length(i))
          cache(k) = m
          m

  /**
    * The value of a `{value, typed_value}` group at row i, inside `depth` objects and arrays, or
    * Missing when both are null
    */
  private def shredded(meta: Metadata, g: StructColumn, i: Int, depth: Int): Any =
    // Only a partially shredded object has both
    def requireNoValue(value: BinaryColumn): Unit =
      if value != null then
        throw ParquetException.corrupt(
          s"VARIANT ${g.field.pathString} has both a value and a typed_value that isn't an object"
        )
    val value =
      g.child("value") match
        case Some(b: BinaryColumn) if !b.isNull(i) =>
          b
        case _ =>
          null
    g.child("typed_value") match
      case Some(t) if !t.isNull(i) =>
        t match
          case o: StructColumn =>
            checkDepth(depth)
            val fields = Seq.newBuilder[(String, Any)]
            o.children
              .foreach {
                case f: StructColumn =>
                  shredded(meta, f, i, depth + 1) match
                    case Missing =>
                    case v       =>
                      fields += f.name -> v
                case other =>
                  throw ParquetException.corrupt(
                    s"shredded VARIANT field ${other.field.pathString} is not a group"
                  )
              }
            if value != null then
              // A partially shredded object: the other fields are in `value`
              binary(meta, value, i, depth) match
                case m: Map[?, ?] =>
                  m.foreach((k, v) => fields += k.toString -> v)
                case _ =>
                  throw ParquetException.corrupt(
                    s"shredded VARIANT object ${g
                        .field
                        .pathString} has a value that isn't an object"
                  )
            VariantObject(CollisionSafeMap.ordered(fields.result().sortBy(_._1)))
          case l: ListColumn =>
            requireNoValue(value)
            checkDepth(depth)
            (l.offsets(i) until l.offsets(i + 1)).map { j =>
              l.elements match
                case e: StructColumn =>
                  shredded(meta, e, j, depth + 1) match
                    case Missing =>
                      null
                    case v =>
                      v
                case other =>
                  throw ParquetException.corrupt(
                    s"shredded VARIANT element ${other.field.pathString} is not a group"
                  )
            }
          case p =>
            requireNoValue(value)
            p.getValue(i)
      case _ =>
        if value == null then
          Missing
        else
          binary(meta, value, i, depth)
    end match

  end shredded

  private def binary(meta: Metadata, b: BinaryColumn, i: Int, depth: Int): Any = Decoder(
    meta,
    b.data,
    b.offsets(i),
    b.length(i)
  ).value(b.offsets(i), depth)

  private def checkDepth(depth: Int): Unit =
    if depth >= MaxDepth then
      throw ParquetException.corrupt(s"VARIANT value nests more than ${MaxDepth} levels deep")

  /** The field-name dictionary of a variant */
  private final class Metadata(b: Array[Byte], off: Int, len: Int):
    private def overrun() = ParquetException.corrupt(s"VARIANT metadata overruns its ${len} bytes")

    if len < 1 then
      throw overrun()

    private val header = b(off) & 0xff
    if (header & 0x0f) != 1 then
      throw ParquetException.unsupported(s"VARIANT metadata version ${header & 0x0f}")

    private val offsetSize = ((header >>> 6) & 3) + 1
    if len < 1 + offsetSize then
      throw overrun()

    private val size    = uint(b, off + 1, offsetSize)
    private val offsets = off + 1 + offsetSize
    // The bytes of the header, the size, and the offsets, in Long as the size may be any Int
    private val prefix = 1L + offsetSize + (size + 1L) * offsetSize
    if size < 0 || prefix > len then
      throw overrun()

    private val strings      = off + prefix.toInt
    private val stringsBytes = uint(b, strings - offsetSize, offsetSize)
    if stringsBytes < 0 || stringsBytes > len - prefix then
      throw overrun()

    checkNames()

    // Names lie in order, so they don't overlap and together take no more than the string bytes.
    // Checked up front as rows, and threads, share a dictionary.
    private def checkNames(): Unit =
      var from = 0
      var p    = offsets
      while p < strings do
        val to = uint(b, p, offsetSize)
        if to < from || to > stringsBytes then
          throw ParquetException.corrupt(
            "VARIANT field names overlap or are outside the dictionary"
          )
        from = to
        p += offsetSize

    private val names = new Array[String](size)

    def name(id: Int): String =
      if id < 0 || id >= size then
        throw ParquetException.corrupt(
          s"VARIANT field id ${id} is outside the dictionary (${size})"
        )
      var s = names(id)
      if s == null then
        val from = uint(b, offsets + id * offsetSize, offsetSize)
        val to   = uint(b, offsets + (id + 1) * offsetSize, offsetSize)
        s = String(b, strings + from, to - from, UTF_8)
        names(id) = s
      s

  end Metadata

  /** An unsigned little-endian integer of 1 to 4 bytes; negative when it doesn't fit an Int */
  private def uint(b: Array[Byte], off: Int, size: Int): Int =
    var v = 0
    var k = 0
    while k < size do
      v |= (b(off + k) & 0xff) << (8 * k)
      k += 1
    v

  /** Decodes the binary-encoded value in the `len` bytes of `b` at `off` */
  private final class Decoder(meta: Metadata, b: Array[Byte], off: Int, len: Int):
    private val end = off + len
    // Values don't overlap, so together they take no more than `len` bytes. Without this budget,
    // children that share bytes could multiply the work at each level.
    private var left = len

    /** Takes the n bytes at p, which is at most `end`, before they are read */
    private def take(p: Int, n: Long): Unit =
      if n < 0 || n > end - p || n > left then
        throw ParquetException.corrupt(
          s"VARIANT value overruns its ${len} bytes, or its fields or elements overlap"
        )
      left -= n.toInt

    /** The count of a container, whose header is at p, with `entry` bytes per element */
    private def count(p: Int, countSize: Int, entry: Int, offsetSize: Int): Int =
      take(p + 1, countSize)
      val n = uint(b, p + 1, countSize)
      // A negative count fails as too large
      // The spec writes the final offset of an empty container too, but nothing needs it
      if n != 0 then
        take(p + 1 + countSize, (n & 0xffffffffL) * entry + offsetSize)
      n

    /** The position of the child whose offset is at p */
    private def child(values: Int, p: Int, offsetSize: Int): Int =
      val o = uint(b, p, offsetSize)
      if o < 0 || o > end - values then
        throw ParquetException.corrupt(
          s"VARIANT value offset ${o & 0xffffffffL} is outside its ${len} bytes"
        )
      values + o

    /** The value at p, inside `depth` objects and arrays */
    def value(p: Int, depth: Int): Any =
      take(p, 1)
      val h  = b(p) & 0xff
      val vh = h >>> 2
      h & 3 match
        case 0 =>
          val n = primitiveSize(p + 1, vh)
          take(p + 1, n)
          primitive(b, p + 1, vh)
        case 1 =>
          // A short string: the length is in the header
          take(p + 1, vh)
          String(b, p + 1, vh, UTF_8)
        case 2 =>
          obj(p, vh, depth)
        case _ =>
          array(p, vh, depth)

    private def obj(p: Int, vh: Int, depth: Int): Any =
      checkDepth(depth)
      val offsetSize = (vh & 3) + 1
      val idSize     = ((vh >>> 2) & 3) + 1
      val countSize  =
        if ((vh >>> 4) & 1) == 1 then
          4
        else
          1
      val n       = count(p, countSize, idSize + offsetSize, offsetSize)
      val ids     = p + 1 + countSize
      val offsets = ids + n * idSize
      val values  = offsets + (n + 1) * offsetSize
      val fields  = IndexedSeq.newBuilder[(String, Any)]
      var k       = 0
      while k < n do
        val name = meta.name(uint(b, ids + k * idSize, idSize))
        fields += name -> value(child(values, offsets + k * offsetSize, offsetSize), depth + 1)
        k += 1
      VariantObject(CollisionSafeMap.ordered(fields.result()))

    private def array(p: Int, vh: Int, depth: Int): Any =
      checkDepth(depth)
      val offsetSize = (vh & 3) + 1
      val countSize  =
        if ((vh >>> 2) & 1) == 1 then
          4
        else
          1
      val n       = count(p, countSize, offsetSize, offsetSize)
      val offsets = p + 1 + countSize
      val values  = offsets + (n + 1) * offsetSize
      // A loop, as each level of IndexedSeq.tabulate adds several stack frames
      val elements = Vector.newBuilder[Any]
      var k        = 0
      while k < n do
        elements += value(child(values, offsets + k * offsetSize, offsetSize), depth + 1)
        k += 1
      elements.result()

    /** The bytes a primitive takes after its header, at p */
    private def primitiveSize(p: Int, id: Int): Long =
      id match
        case 0 | 1 | 2 =>
          0
        case 3 =>
          1
        case 4 =>
          2
        case 5 | 11 | 14 =>
          4
        case 6 | 7 | 12 | 13 | 17 | 18 | 19 =>
          8
        case 8 =>
          5
        case 9 =>
          9
        case 10 =>
          17
        case 15 | 16 =>
          // A 4-byte length, then the bytes
          if end - p < 4 then
            4
          else
            4L + (Bytes.intLE(b, p) & 0xffffffffL)
        case 20 =>
          16
        case other =>
          throw ParquetException.unsupported(s"VARIANT primitive type ${other}")

  end Decoder

  /** The primitive at p, whose bytes were checked */
  private def primitive(b: Array[Byte], p: Int, id: Int): Any =
    id match
      case 0 =>
        null
      case 1 =>
        true
      case 2 =>
        false
      case 3 =>
        b(p).toInt
      case 4 =>
        ((b(p) & 0xff) | (b(p + 1) << 8)).toShort.toInt
      case 5 =>
        Bytes.intLE(b, p)
      case 6 =>
        Bytes.longLE(b, p)
      case 7 =>
        java.lang.Double.longBitsToDouble(Bytes.longLE(b, p))
      case 8 =>
        BigDecimal(BigInt(Bytes.intLE(b, p + 1)), b(p) & 0xff)
      case 9 =>
        BigDecimal(BigInt(Bytes.longLE(b, p + 1)), b(p) & 0xff)
      case 10 =>
        // 16 bytes of little-endian two's complement
        val be = new Array[Byte](16)
        var k  = 0
        while k < 16 do
          be(k) = b(p + 16 - k)
          k += 1
        BigDecimal(BigInt(be), b(p) & 0xff)
      case 11 =>
        LocalDate.ofEpochDay(Bytes.intLE(b, p).toLong)
      case 12 | 13 =>
        LogicalValues.timestamp(Bytes.longLE(b, p), format.TimeUnit.MICROS)
      case 14 =>
        java.lang.Float.intBitsToFloat(Bytes.intLE(b, p))
      case 15 =>
        val n = Bytes.intLE(b, p)
        java.util.Arrays.copyOfRange(b, p + 4, p + 4 + n)
      case 16 =>
        String(b, p + 4, Bytes.intLE(b, p), UTF_8)
      case 17 =>
        LogicalValues.localTime(Bytes.longLE(b, p), format.TimeUnit.MICROS)
      case 18 | 19 =>
        LogicalValues.timestamp(Bytes.longLE(b, p), format.TimeUnit.NANOS)
      case 20 =>
        java.util.UUID(Bytes.longBE(b, p), Bytes.longBE(b, p + 8))
      case other =>
        throw ParquetException.unsupported(s"VARIANT primitive type ${other}")

end Variant
