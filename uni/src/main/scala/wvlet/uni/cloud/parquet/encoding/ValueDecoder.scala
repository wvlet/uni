package wvlet.uni.cloud.parquet.encoding

import wvlet.uni.io.codec.Bytes
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.column.*
import wvlet.uni.cloud.parquet.format.Encoding
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.io.ByteReader

/** Decodes the non-null values of a page into a value buffer */
private[parquet] object ValueDecoder:

  /**
    * A buffer for values of `tpe`. With `int32AsLong`, INT32 values go in a [[LongBuffer]], widened
    * as they are decoded, so a column read as Long needs no Int array and no widening copy.
    */
  def newBuffer(tpe: PhysicalType, capacity: Int, int32AsLong: Boolean = false): ValueBuffer =
    tpe match
      case PhysicalType.BOOLEAN =>
        BooleanBuffer(capacity)
      case PhysicalType.INT32 if int32AsLong =>
        LongBuffer(capacity)
      case PhysicalType.INT32 =>
        IntBuffer(capacity)
      case PhysicalType.INT64 =>
        LongBuffer(capacity)
      case PhysicalType.FLOAT =>
        FloatBuffer(capacity)
      case PhysicalType.DOUBLE =>
        DoubleBuffer(capacity)
      case PhysicalType.INT96 | PhysicalType.BYTE_ARRAY | PhysicalType.FIXED_LEN_BYTE_ARRAY =>
        BinaryBuffer(capacity)

  /** Bytes per value in the buffer [[newBuffer]] makes: the offset of a binary value */
  def slotWidth(tpe: PhysicalType, int32AsLong: Boolean = false): Int =
    tpe match
      case PhysicalType.BOOLEAN =>
        1
      case PhysicalType.INT32 if int32AsLong =>
        8
      case PhysicalType.INT32 | PhysicalType.FLOAT =>
        4
      case PhysicalType.INT64 | PhysicalType.DOUBLE =>
        8
      case PhysicalType.INT96 | PhysicalType.BYTE_ARRAY | PhysicalType.FIXED_LEN_BYTE_ARRAY =>
        4

  /** The byte width of fixed-size values, or -1 for BYTE_ARRAY */
  def fixedWidth(tpe: PhysicalType, typeLength: Int): Int =
    tpe match
      case PhysicalType.INT32 | PhysicalType.FLOAT =>
        4
      case PhysicalType.INT64 | PhysicalType.DOUBLE =>
        8
      case PhysicalType.INT96 =>
        12
      case PhysicalType.FIXED_LEN_BYTE_ARRAY =>
        if typeLength <= 0 then
          throw ParquetException.corrupt(s"FIXED_LEN_BYTE_ARRAY has invalid length ${typeLength}")
        typeLength
      case PhysicalType.BOOLEAN | PhysicalType.BYTE_ARRAY =>
        -1

  /** How many dictionary indices are expanded at a time */
  final val DictionaryBlock = 1024

  /**
    * The fewest bytes that `n` values of this encoding take in a page, so a value count that the
    * page's bytes cannot hold is rejected before a buffer is sized by it. Encodings with runs (RLE,
    * dictionary indices, DELTA) can hold any count in a few bytes, so theirs is 0.
    */
  def minBytes(encoding: Encoding, tpe: PhysicalType, typeLength: Int, n: Int): Long =
    encoding match
      case Encoding.PLAIN =>
        tpe match
          case PhysicalType.BOOLEAN =>
            (n.toLong + 7) / 8
          case PhysicalType.BYTE_ARRAY =>
            // A 4-byte length per value
            4L * n
          case _ =>
            n.toLong * fixedWidth(tpe, typeLength)
      case Encoding.BYTE_STREAM_SPLIT =>
        n.toLong * math.max(fixedWidth(tpe, typeLength), 0)
      case _ =>
        0L

  /**
    * Bytes per value that decoding a page of this encoding allocates besides the value buffer, for
    * checking a page against the decode budget before it is decoded
    */
  def scratchBytesPerValue(encoding: Encoding, tpe: PhysicalType, typeLength: Int): Int =
    encoding match
      // DELTA_BINARY_PACKED lengths, and prefix lengths too, as Long arrays
      case Encoding.DELTA_LENGTH_BYTE_ARRAY =>
        8
      case Encoding.DELTA_BYTE_ARRAY =>
        16
      // The values joined back into PLAIN order
      case Encoding.BYTE_STREAM_SPLIT =>
        math.max(fixedWidth(tpe, typeLength), 0)
      case _ =>
        0

  def decode(
      encoding: Encoding,
      tpe: PhysicalType,
      typeLength: Int,
      buf: Array[Byte],
      start: Int,
      end: Int,
      n: Int,
      out: ValueBuffer,
      dictionary: Option[ValueBuffer],
      scratch: Array[Int] = null,
      maxDataBytes: Long = Long.MaxValue
  ): Unit =
    if n > 0 then
      encoding match
        case Encoding.PLAIN =>
          decodePlain(tpe, typeLength, buf, start, end, n, out)
        case Encoding.PLAIN_DICTIONARY | Encoding.RLE_DICTIONARY =>
          val dict = dictionary.getOrElse(
            throw ParquetException.corrupt("dictionary-encoded page without a dictionary page")
          )
          if start >= end then
            throw ParquetException.corrupt("dictionary index data is empty")
          val bitWidth = buf(start) & 0xff
          // Indices are expanded and looked up one block at a time, so a page never needs an index
          // array of its own size. They go in `scratch` when it holds a block.
          val block   = math.min(n, DictionaryBlock)
          val indices =
            if scratch != null && scratch.length >= block then
              scratch
            else
              new Array[Int](block)
          RleBitPackedDecoder(buf, start + 1, end, bitWidth).readDictionary(out, dict, n, indices)
        case Encoding.RLE if tpe == PhysicalType.BOOLEAN =>
          // A 4-byte length, then RLE with bit width 1
          val r   = ByteReader(buf, start, end)
          val len = r.readIntLE()
          r.ensure(len)
          // Expanded one block at a time, so a long run needs no Int array of the page's size
          val bits = new Array[Int](math.min(n, DictionaryBlock))
          val d    = RleBitPackedDecoder(buf, r.pos, r.pos + len, 1)
          val b    = out.asInstanceOf[BooleanBuffer]
          b.ensure(n)
          var done = 0
          while done < n do
            val k = math.min(bits.length, n - done)
            d.read(bits, 0, k)
            var i = 0
            while i < k do
              b.values(b.size + i) = bits(i) != 0
              i += 1
            b.size += k
            done += k
        case Encoding.DELTA_BINARY_PACKED =>
          DeltaDecoder.decodeBinaryPacked(tpe, buf, start, end, n, out)
        // The column's type comes from the file, so an encoding for byte arrays may arrive on a
        // column of numbers
        case Encoding.DELTA_LENGTH_BYTE_ARRAY if tpe == PhysicalType.BYTE_ARRAY =>
          DeltaDecoder.decodeLengthByteArray(buf, start, end, n, out.asInstanceOf[BinaryBuffer])
        case Encoding.DELTA_BYTE_ARRAY
            if tpe == PhysicalType.BYTE_ARRAY || tpe == PhysicalType.FIXED_LEN_BYTE_ARRAY =>
          DeltaDecoder.decodeByteArray(
            buf,
            start,
            end,
            n,
            out.asInstanceOf[BinaryBuffer],
            maxDataBytes
          )
        case Encoding.BYTE_STREAM_SPLIT =>
          decodeByteStreamSplit(tpe, typeLength, buf, start, end, n, out)
        case other =>
          throw ParquetException.unsupported(s"${other} encoding for ${tpe} values")

  def decodePlain(
      tpe: PhysicalType,
      typeLength: Int,
      buf: Array[Byte],
      start: Int,
      end: Int,
      n: Int,
      out: ValueBuffer
  ): Unit =
    val r = ByteReader(buf, start, end)
    tpe match
      case PhysicalType.BOOLEAN =>
        ensureBytes(r, (n.toLong + 7) / 8)
        val b = out.asInstanceOf[BooleanBuffer]
        b.ensure(n)
        var i = 0
        while i < n do
          b.values(b.size + i) = ((buf(start + (i >>> 3)) >>> (i & 7)) & 1) != 0
          i += 1
        b.size += n
      case PhysicalType.INT32 =>
        ensureBytes(r, n.toLong * 4)
        out match
          case b: LongBuffer =>
            // INT32 values read as Long (see [[newBuffer]]) are widened as they are decoded
            b.ensure(n)
            Bytes.intsAsLongsLE(buf, start, b.values, b.size, n)
            b.size += n
          case _ =>
            val b = out.asInstanceOf[IntBuffer]
            b.ensure(n)
            Bytes.intsLE(buf, start, b.values, b.size, n)
            b.size += n
      case PhysicalType.INT64 =>
        ensureBytes(r, n.toLong * 8)
        val b = out.asInstanceOf[LongBuffer]
        b.ensure(n)
        Bytes.longsLE(buf, start, b.values, b.size, n)
        b.size += n
      case PhysicalType.FLOAT =>
        ensureBytes(r, n.toLong * 4)
        val b = out.asInstanceOf[FloatBuffer]
        b.ensure(n)
        Bytes.floatsLE(buf, start, b.values, b.size, n)
        b.size += n
      case PhysicalType.DOUBLE =>
        ensureBytes(r, n.toLong * 8)
        val b = out.asInstanceOf[DoubleBuffer]
        b.ensure(n)
        Bytes.doublesLE(buf, start, b.values, b.size, n)
        b.size += n
      case PhysicalType.BYTE_ARRAY =>
        // Before the count sizes anything: a dictionary page's count is not bounded otherwise
        ensureBytes(r, 4L * n)
        val b = out.asInstanceOf[BinaryBuffer]
        b.ensureValues(n)
        // The values' bytes are the page's bytes less a 4-byte length per value. Reserving them
        // up front saves doubling the data array as the values arrive; an empty buffer gets
        // exactly that, so a one-page chunk's data needs no trimming or regrowth
        val bytes = math.max(0, end - start - 4 * n)
        if b.size == 0 then
          b.reserveData(bytes)
        else
          b.ensureData(bytes)
        var i = 0
        while i < n do
          val len = r.readIntLE()
          r.ensure(len)
          b.add(buf, r.pos, len)
          r.pos += len
          i += 1
      case PhysicalType.INT96 | PhysicalType.FIXED_LEN_BYTE_ARRAY =>
        val w = fixedWidth(tpe, typeLength)
        ensureBytes(r, n.toLong * w)
        val b = out.asInstanceOf[BinaryBuffer]
        b.ensureValues(n)
        b.ensureData(n * w)
        var i = 0
        while i < n do
          b.add(buf, start + i * w, w)
          i += 1
    end match

  end decodePlain

  private def ensureBytes(r: ByteReader, n: Long): Unit =
    if n > r.remaining then
      throw ParquetException.corrupt(s"page needs ${n} bytes of values, but has ${r.remaining}")

  /** BYTE_STREAM_SPLIT stores byte k of every value in stream k */
  private def decodeByteStreamSplit(
      tpe: PhysicalType,
      typeLength: Int,
      buf: Array[Byte],
      start: Int,
      end: Int,
      n: Int,
      out: ValueBuffer
  ): Unit =
    val w = fixedWidth(tpe, typeLength)
    if w <= 0 then
      throw ParquetException.unsupported(s"BYTE_STREAM_SPLIT encoding for ${tpe} values")
    // The streams span the whole page, which may hold more values than `n` only if it is corrupt
    val total = (end - start).toLong
    if total % w != 0 || total / w < n then
      throw ParquetException.corrupt("BYTE_STREAM_SPLIT data has the wrong size")
    val count  = (total / w).toInt
    val joined = new Array[Byte](n * w)
    var i      = 0
    while i < n do
      var k = 0
      while k < w do
        joined(i * w + k) = buf(start + k * count + i)
        k += 1
      i += 1
    decodePlain(tpe, typeLength, joined, 0, joined.length, n, out)

end ValueDecoder
