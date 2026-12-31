package wvlet.uni.cloud.arrow

import wvlet.uni.cloud.arrow.format.FlatBufferTable
import wvlet.uni.cloud.arrow.format.FlatBufferTable.corrupt
import wvlet.uni.cloud.arrow.format.FlatBufferTable.int32
import wvlet.uni.cloud.arrow.format.FlatBufferTable.int64
import wvlet.uni.cloud.parquet.ByteSource
import wvlet.uni.cloud.parquet.ColumnBatch
import wvlet.uni.cloud.parquet.ColumnVector
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.io.codec.Lz4Frame
import wvlet.uni.io.codec.Zstd
import wvlet.uni.util.CollisionSafeMap

import java.io.EOFException
import java.io.InputStream

/**
  * Reads an Arrow IPC stream: the schema when opened, then one [[ColumnBatch]] per record batch.
  * The vectors are those [[ArrowSchema.toParquet]] describes for [[schema]], so a batch reads back
  * as the vectors a writer of the same schema took.
  *
  * A stream that ends without the end-of-stream marker reads as the batches it holds; check
  * [[sawEndOfStream]] when a complete result matters.
  */
class ArrowStreamReader private[arrow] (in: InputStream) extends AutoCloseable:
  import ArrowReading.*

  private var eos    = false
  private var ended  = false
  private var closed = false

  private val (arrowSchema, decoder) =
    val m = readMessage()
    if m == null then
      throw ArrowException("The Arrow stream has no schema")
    if m.headerType != HeaderSchema then
      throw ArrowException(s"The Arrow stream starts with a ${headerName(m.headerType)} message")
    readSchema(m.header)

  /** The schema of the stream */
  val schema: ArrowSchema = arrowSchema

  /** Whether the stream ended with the end-of-stream marker; false until the batches are read */
  def sawEndOfStream: Boolean = eos

  /** The record batches not read yet, read one at a time from the input */
  def readBatches(): Iterator[ColumnBatch] =
    new Iterator[ColumnBatch]:
      private var nextBatch: ColumnBatch = null
      def hasNext: Boolean               =
        if nextBatch == null && !ended then
          nextBatch = readBatch()
        nextBatch != null
      def next(): ColumnBatch =
        if !hasNext then
          throw java.util.NoSuchElementException("No more Arrow record batches")
        val b = nextBatch
        nextBatch = null
        b

  private def readBatch(): ColumnBatch =
    val m = readMessage()
    if m == null then
      ended = true
      null
    else
      m.headerType match
        case HeaderRecordBatch =>
          decoder.decode(m.header, m.body, 0, m.body.length)
        case other =>
          throw ArrowException(s"A ${headerName(other)} message is not supported in a stream")

  override def close(): Unit =
    if !closed then
      closed = true
      in.close()

  /** The next message, or null at the end of the stream */
  private def readMessage(): Message =
    val first = readIntOrEof()
    if first.isEmpty then
      null
    else
      val len =
        first.get match
          case -1 =>
            readInt()
          case 0 =>
            0
          case _ =>
            throw ArrowException(
              "Arrow streams without the continuation marker (written before Arrow 0.15) are not supported"
            )
      if len == 0 then
        eos = true
        null
      else
        if len < 0 || len > MaxMetadataLength then
          corrupt(s"message metadata of ${len} bytes")
        val meta = readGrowing(len, InitialMetadataBuffer)
        parseMessage(meta, 0, len, body = readBody)

  private def readIntOrEof(): Option[Int] =
    val b0 = in.read()
    if b0 < 0 then
      None
    else
      val rest = readFully(3)
      Some(
        (b0 & 0xff) | ((rest(0) & 0xff) << 8) | ((rest(1) & 0xff) << 16) | ((rest(2) & 0xff) << 24)
      )

  private def readInt(): Int = int32(readFully(4), 0)

  private def readFully(n: Int): Array[Byte] =
    val a = new Array[Byte](n)
    fill(a, 0, n)
    a

  private def fill(a: Array[Byte], from: Int, to: Int): Unit =
    var p = from
    while p < to do
      val r = in.read(a, p, to - p)
      if r < 0 then
        throw ArrowException("The Arrow stream is truncated", EOFException())
      p += r

  private def readBody(length: Long): Array[Byte] =
    if length < 0 || length > MaxBodyLength then
      corrupt(s"a message body of ${length} bytes")
    readGrowing(length.toInt, InitialBodyBuffer)

  /** `n` bytes, growing the array as they arrive so a false length cannot allocate it all */
  private def readGrowing(n: Int, initial: Int): Array[Byte] =
    var a = new Array[Byte](math.min(n, initial))
    var p = 0
    while p < n do
      if p == a.length then
        a = java.util.Arrays.copyOf(a, math.min(n.toLong, a.length.toLong * 2).toInt)
      fill(a, p, a.length)
      p = a.length
    a

end ArrowStreamReader

/**
  * Reads an Arrow IPC file (`.arrow`) through its footer, which lists every record batch, so any
  * batch can be read without the ones before it.
  */
class ArrowFileReader private[arrow] (source: ByteSource) extends AutoCloseable:
  import ArrowReading.*

  private val (arrowSchema, decoder, blocks) =
    val size = source.size
    if size < 6 + 2 + 4 + 6 then
      throw ArrowException(s"${source.name} is too short for an Arrow file (${size} bytes)")
    if !source.read(0, 6).sameElements(Magic) then
      throw ArrowException(s"${source.name} is not an Arrow file: the ARROW1 magic is missing")
    val tail = source.read(size - 10, 10)
    if !tail.slice(4, 10).sameElements(Magic) then
      throw ArrowException(s"${source.name} is not an Arrow file: the trailing magic is missing")
    val footerLength = int32(tail, 0)
    if footerLength <= 0 || footerLength > size - 18 || footerLength > MaxMetadataLength then
      corrupt(s"a footer of ${footerLength} bytes")
    val footer = source.read(size - 10 - footerLength, footerLength)
    val root   = FlatBufferTable.root(footer, 0, footer.length)
    val schema = root.table(1)
    if schema == null then
      corrupt("the footer has no schema")
    val (fs, dec) = readSchema(schema)
    val (s, n)    = root.vector(3, 24)
    val bs        = (0 until n).map { i =>
      val p          = s + 24 * i
      val offset     = root.readLong(p)
      val metaLength = root.readInt(p + 8)
      val bodyLength = root.readLong(p + 16)
      val end        = size - 10
      if offset < 8 || metaLength < 8 || bodyLength < 0 || bodyLength > MaxBodyLength ||
        metaLength > MaxMetadataLength || offset > end || metaLength > end - offset ||
        bodyLength > end - offset - metaLength
      then
        corrupt(s"record batch block ${i} at ${offset} is outside the file")
      Block(offset, metaLength, bodyLength)
    }
    (fs, dec, bs)

  end val

  /** The schema of the file */
  val schema: ArrowSchema = arrowSchema

  /** The number of record batches */
  def numBatches: Int = blocks.size

  /** Record batch i (0-based) */
  def readBatch(i: Int): ColumnBatch =
    if i < 0 || i >= blocks.size then
      throw IndexOutOfBoundsException(s"Batch ${i} of ${blocks.size}")
    val blk  = blocks(i)
    val meta = source.read(blk.offset, blk.metaLength)
    if int32(meta, 0) != -1 then
      throw ArrowException(
        "Arrow files without the continuation marker (written before Arrow 0.15) are not supported"
      )
    val len = int32(meta, 4)
    if len < 0 || len > blk.metaLength - 8 then
      corrupt(s"block ${i} has ${len} bytes of metadata in ${blk.metaLength}")
    val m = parseMessage(
      meta,
      8,
      8 + len,
      body =
        bodyLength =>
          if bodyLength != blk.bodyLength then
            corrupt(s"block ${i} says ${blk.bodyLength} body bytes, its message ${bodyLength}")
          source.read(blk.offset + blk.metaLength, bodyLength.toInt)
    )
    if m.headerType != HeaderRecordBatch then
      corrupt(s"block ${i} holds a ${headerName(m.headerType)} message")
    decoder.decode(m.header, m.body, 0, m.body.length)

  /** Every record batch in order, read one at a time */
  def readBatches(): Iterator[ColumnBatch] = Iterator.range(0, numBatches).map(readBatch)

  override def close(): Unit = source.close()

end ArrowFileReader

private[arrow] object ArrowReading:
  final val HeaderSchema      = 1
  final val HeaderDictionary  = 2
  final val HeaderRecordBatch = 3

  final val MaxMetadataLength = 64 * 1024 * 1024
  final val MaxBodyLength     = Int.MaxValue - 16L
  final val InitialBodyBuffer = 1 << 20
  // More than the metadata of most messages, so that it is read without growing
  final val InitialMetadataBuffer = 1 << 16
  final val MaxDepth              = 64
  final val MaxNullRows           = 1 << 26
  final val MaxFields             = 1 << 16
  // Writers may pad a buffer past what its rows need
  final val BufferSlack = 4096L
  // Views can share a value, and compressed data can hold values that no view uses, so neither is
  // bounded by the size of the input
  final val MaxExtraViewBytes = 512L * 1024 * 1024

  val Magic: Array[Byte] = "ARROW1".getBytes(java.nio.charset.StandardCharsets.US_ASCII)

  case class Block(offset: Long, metaLength: Int, bodyLength: Long)

  case class Message(headerType: Int, header: FlatBufferTable, body: Array[Byte])

  def headerName(t: Int): String =
    t match
      case HeaderSchema =>
        "Schema"
      case HeaderDictionary =>
        "DictionaryBatch"
      case HeaderRecordBatch =>
        "RecordBatch"
      case 4 =>
        "Tensor"
      case 5 =>
        "SparseTensor"
      case other =>
        s"unknown (${other})"

  def parseMessage(meta: Array[Byte], start: Int, end: Int, body: Long => Array[Byte]): Message =
    val m       = FlatBufferTable.root(meta, start, end)
    val version = m.short(0, 0)
    // V4 (3) and V5 (4) differ only in union buffers, which this reader rejects
    if version < 3 then
      throw ArrowException(s"Arrow metadata version ${version} is not supported (V4 or later)")
    val headerType = m.byte(1, 0)
    val header     = m.table(2)
    if header == null then
      corrupt("a message has no header")
    Message(headerType, header, body(m.long(3, 0L)))

  def readSchema(t: FlatBufferTable): (ArrowSchema, BatchDecoder) =
    if t.short(0, 0) != 0 then
      throw ArrowException("Big-endian Arrow data is not supported")
    val count  = Array(0)
    val fields = t.tables(1).map(f => readField(f, "", 0, count))
    val schema = ArrowSchema(fields, keyValues(t, 2))
    (schema, BatchDecoder(fields, schema.toParquet.fields))

  private def keyValues(t: FlatBufferTable, slot: Int): Map[String, String] = CollisionSafeMap.from(
    t.tables(slot)
      .map(kv => Option(kv.string(0)).getOrElse("") -> Option(kv.string(1)).getOrElse(""))
  )

  private def unit(u: Int, path: String): ArrowTimeUnit =
    if u < 0 || u > 3 then
      unsupported(path, s"time unit ${u}")
    ArrowTimeUnit.fromOrdinal(u)

  private def unsupported(path: String, what: String): Nothing =
    throw ArrowException(s"Cannot read Arrow column ${path}: ${what} is not supported")

  private def readField(
      f: FlatBufferTable,
      parent: String,
      depth: Int,
      count: Array[Int]
  ): ArrowField =
    count(0) += 1
    if count(0) > MaxFields then
      corrupt(s"the schema has over ${MaxFields} fields")
    val name = Option(f.string(0)).getOrElse("")
    val path =
      if parent.isEmpty then
        name
      else
        s"${parent}.${name}"
    if depth > MaxDepth then
      unsupported(path, s"nesting deeper than ${MaxDepth}")
    if f.has(4) then
      unsupported(path, "dictionary encoding")
    val tt  = f.table(3)
    val tag = f.byte(2, 0)
    def p   =
      if tt == null then
        corrupt(s"column ${path} has no type table")
      else
        tt
    import ArrowType as T
    val tpe: ArrowType =
      tag match
        case 1 =>
          T.Null
        case 2 =>
          val w = p.int(0, 0)
          if w != 8 && w != 16 && w != 32 && w != 64 then
            unsupported(path, s"int bit width ${w}")
          T.Int(w, p.bool(1, false))
        case 3 =>
          p.short(0, 0) match
            case 0 =>
              T.FloatingPoint(16)
            case 1 =>
              T.FloatingPoint(32)
            case 2 =>
              T.FloatingPoint(64)
            case other =>
              unsupported(path, s"float precision ${other}")
        case 4 =>
          T.Binary
        case 5 =>
          T.Utf8
        case 6 =>
          T.Bool
        case 7 =>
          T.Decimal(p.int(0, 0), p.int(1, 0), p.int(2, 128))
        case 8 =>
          if p.short(0, 1) != 0 then
            unsupported(path, "date64")
          T.Date32
        case 9 =>
          val u        = unit(p.short(0, 1), path)
          val w        = p.int(1, 32)
          val expected =
            if u == ArrowTimeUnit.SECOND || u == ArrowTimeUnit.MILLISECOND then
              32
            else
              64
          if w != expected then
            unsupported(path, s"time of ${w} bits in ${u}")
          T.Time(u)
        case 10 =>
          T.Timestamp(unit(p.short(0, 0), path), Option(p.string(1)))
        case 11 =>
          if p.short(0, 0) == 2 then
            T.IntervalMonthDayNano
          else
            unsupported(path, "interval(year_month) and interval(day_time)")
        case 12 =>
          T.List
        case 13 =>
          T.Struct
        case 15 =>
          T.FixedSizeBinary(p.int(0, 0))
        case 17 =>
          T.Map(p.bool(0, false))
        case 18 =>
          T.Duration(unit(p.short(0, 1), path))
        case 19 =>
          T.LargeBinary
        case 20 =>
          T.LargeUtf8
        case 23 =>
          T.BinaryView
        case 24 =>
          T.Utf8View
        case other =>
          unsupported(path, typeName(other))
    val children = f.tables(5).map(c => readField(c, path, depth + 1, count))
    ArrowField(name, tpe, f.bool(1, false), children, keyValues(f, 6))

  end readField

  private def typeName(tag: Int): String =
    tag match
      case 14 =>
        "union"
      case 16 =>
        "fixed_size_list"
      case 21 =>
        "large_list"
      case 22 =>
        "run_end_encoded"
      case 25 =>
        "list_view"
      case 26 =>
        "large_list_view"
      case other =>
        s"type ${other}"

end ArrowReading

/** Decodes record batches of one schema into [[ColumnBatch]]es */
private[arrow] final class BatchDecoder(
    fields: IndexedSeq[ArrowField],
    parquet: IndexedSeq[ParquetField]
):
  import ArrowType as T

  private final class Buf(val a: Array[Byte], val off: Int, val len: Int)

  def decode(rb: FlatBufferTable, body: Array[Byte], bodyStart: Int, bodyLength: Int): ColumnBatch =
    val length = rb.long(0, 0L)
    if length < 0 || length > Int.MaxValue then
      corrupt(s"a record batch of ${length} rows")
    val (nodeStart, numNodes)   = rb.vector(1, 16)
    val (bufStart, numBufs)     = rb.vector(2, 16)
    val compression             = rb.table(3)
    val (countStart, numCounts) = rb.vector(4, 8)
    val codec                   =
      if compression == null then
        -1
      else
        if compression.byte(1, 0) != 0 then
          throw ArrowException("Only per-buffer Arrow body compression is supported")
        compression.byte(0, 0) match
          case c @ (0 | 1) =>
            c
          case other =>
            throw ArrowException(s"Arrow compression codec ${other} is not supported")
    var node           = 0
    var buf            = 0
    var nullRows       = 0L
    var viewCols       = 0
    var extraViewBytes = ArrowReading.MaxExtraViewBytes

    def nextNode(): (Int, Int) =
      if node >= numNodes then
        corrupt("the record batch has too few field nodes")
      val p = nodeStart + 16 * node
      node += 1
      val n     = rb.readLong(p)
      val nulls = rb.readLong(p + 8)
      if n < 0 || n > Int.MaxValue || nulls < 0 || nulls > n then
        corrupt(s"a field node of ${n} rows and ${nulls} nulls")
      (n.toInt, nulls.toInt)

    /** The next buffer; a compressed one must not claim more than `limit` bytes (plus padding) */
    def nextBuffer(limit: Long, path: String = ""): Buf =
      if buf >= numBufs then
        corrupt("the record batch has too few buffers")
      val p = bufStart + 16 * buf
      buf += 1
      val off = rb.readLong(p)
      val len = rb.readLong(p + 8)
      if off < 0 || len < 0 || off > bodyLength || len > bodyLength - off then
        corrupt(s"a buffer of ${len} bytes at ${off} is outside the ${bodyLength}-byte body")
      val start = bodyStart + off.toInt
      if codec < 0 || len == 0 then
        Buf(body, start, len.toInt)
      else
        if len < 8 then
          corrupt(s"a compressed buffer of ${len} bytes")
        val size = int64(body, start)
        if size == -1L then
          Buf(body, start + 8, len.toInt - 8)
        else if size < 0 || size > ArrowReading.MaxBodyLength ||
          size > limit + ArrowReading.BufferSlack
        then
          val of =
            if path.isEmpty then
              ""
            else
              s" of ${path}"
          corrupt(s"a buffer${of} that decompresses to ${size} bytes, over the limit of ${limit}")
        else
          val out =
            try
              if codec == 0 then
                Lz4Frame.decompress(body, start + 8, len.toInt - 8, size.toInt)
              else
                Zstd.decompress(body, start + 8, len.toInt - 8, size.toInt)
            catch
              case e: ArrowException =>
                throw e
              case e: Exception =>
                throw ArrowException(s"Cannot decompress an Arrow buffer: ${e.getMessage}", e)
          if out.length != size then
            corrupt(s"a buffer decompressed to ${out.length} bytes, not ${size}")
          Buf(out, 0, out.length)
      end if
    end nextBuffer

    /** The number of data buffers of the next view column */
    def nextVariadicCount(path: String): Int =
      if viewCols >= numCounts then
        corrupt(s"column ${path} has no variadic buffer count")
      val c = rb.readLong(countStart + 8 * viewCols)
      viewCols += 1
      if c < 0 || c > numBufs - buf then
        corrupt(s"column ${path} has ${c} data buffers, but ${numBufs - buf} are left")
      c.toInt

    def need(b: Buf, bytes: Long, what: String): Unit =
      if b.len < bytes then
        corrupt(s"${what} has ${b.len} bytes, less than the ${bytes} it needs")

    def validity(b: Buf, n: Int, nullCount: Int, path: String): Array[Boolean] =
      if nullCount == 0 then
        null
      else
        if b.len == 0 then
          corrupt(s"column ${path} has ${nullCount} nulls and no validity bitmap")
        need(b, (n + 7L) / 8, s"the validity bitmap of ${path}")
        val nulls = new Array[Boolean](n)
        var i     = 0
        while i < n do
          nulls(i) = (b.a(b.off + (i >> 3)) & (1 << (i & 7))) == 0
          i += 1
        nulls

    /** n + 1 offsets, rebased to start at 0, and the first offset */
    def offsets(b: Buf, n: Int, large: Boolean, path: String): (Array[Int], Long) =
      if n == 0 && b.len == 0 then
        (new Array[Int](1), 0L)
      else
        val w =
          if large then
            8
          else
            4
        need(b, (n + 1L) * w, s"the offsets of ${path}")
        val out              = new Array[Int](n + 1)
        def at(i: Int): Long =
          if large then
            int64(b.a, b.off + 8 * i)
          else
            int32(b.a, b.off + 4 * i).toLong
        val first = at(0)
        if first < 0 then
          corrupt(s"column ${path} has a negative offset")
        var prev = first
        var i    = 1
        while i <= n do
          val o = at(i)
          if o < prev then
            corrupt(s"the offsets of ${path} decrease at row ${i - 1}")
          if o - first > Int.MaxValue - 16 then
            throw ArrowException(s"Cannot read Arrow column ${path}: values over 2 GB in a batch")
          out(i) = (o - first).toInt
          prev = o
          i += 1
        (out, first)

    def copy(b: Buf, from: Long, n: Int, what: String): Array[Byte] =
      need(b, from + n, what)
      val a = new Array[Byte](n)
      System.arraycopy(b.a, b.off + from.toInt, a, 0, n)
      a

    /** The values of 16-byte views, copied into one array */
    def views(pf: ParquetField, n: Int, nulls: Array[Boolean], path: String): BinaryColumn =
      val v = nextBuffer(n * 16L)
      need(v, n * 16L, s"the views of ${path}")
      val count                      = nextVariadicCount(path)
      val out                        = new Array[Int](n + 1)
      val used                       = new Array[Long](count)
      inline def at(i: Int): Int     = v.off + 16 * i
      inline def index(i: Int): Int  = int32(v.a, at(i) + 8)
      inline def offset(i: Int): Int = int32(v.a, at(i) + 12)
      var total                      = 0L
      var i                          = 0
      while i < n do
        if nulls == null || !nulls(i) then
          val len = int32(v.a, at(i))
          if len < 0 then
            corrupt(s"row ${i} of ${path} has a negative length")
          if len > BatchEncoder.InlineView then
            val x = index(i)
            if x < 0 || x >= count || offset(i) < 0 then
              corrupt(s"row ${i} of ${path} points outside its ${count} data buffers")
            used(x) = math.max(used(x), offset(i).toLong + len)
          total += len
          if total > ArrowReading.MaxBodyLength then
            throw ArrowException(s"Cannot read Arrow column ${path}: values over 2 GB in a batch")
        out(i + 1) = total.toInt
        i += 1
      val buffers =
        Array.tabulate(count) { x =>
          // Writers may send data that no view uses, such as the rest of a sliced array
          val b = nextBuffer(used(x) + extraViewBytes, path)
          need(b, used(x), s"data buffer ${x} of ${path}")
          if b.a ne body then
            extraViewBytes -= math.max(0L, b.len - used(x))
          b
        }
      val stored = buffers.foldLeft(n * BatchEncoder.InlineView.toLong)(_ + _.len)
      extraViewBytes -= math.max(0L, total - stored)
      if extraViewBytes < 0 then
        throw ArrowException(
          s"Cannot read Arrow column ${path}: its batch has over ${ArrowReading
              .MaxExtraViewBytes} bytes of shared or unused view data"
        )
      val data = new Array[Byte](total.toInt)
      i = 0
      while i < n do
        val len = out(i + 1) - out(i)
        if len > BatchEncoder.InlineView then
          val b = buffers(index(i))
          System.arraycopy(b.a, b.off + offset(i), data, out(i), len)
        else
          var j = 0
          while j < len do
            data(out(i) + j) = v.a(at(i) + 4 + j)
            j += 1
        i += 1
      BinaryColumn(pf, out, data, nulls)

    end views

    def slice(v: ColumnVector, from: Int, to: Int): ColumnVector =
      if from == 0 && to == v.size then
        v
      else
        ColumnVector.take(v, Array.range(from, to))

    def group(pf: ParquetField): ParquetField.Group = pf.asInstanceOf[ParquetField.Group]

    def col(f: ArrowField, pf: ParquetField, path: String): ColumnVector =
      val (n, nullCount) = nextNode()
      f.tpe match
        case T.Null =>
          // No buffer bounds the rows of a null column, so a corrupt length must not allocate
          nullRows += n
          if nullRows > ArrowReading.MaxNullRows then
            corrupt(s"null columns hold over ${ArrowReading.MaxNullRows} rows in one batch")
          IntColumn(pf, new Array[Int](n), Array.fill(n)(true))
        case tpe =>
          val nulls = validity(nextBuffer((n + 7L) / 8), n, nullCount, path)
          tpe match
            case T.Bool =>
              val d = nextBuffer((n + 7L) / 8)
              need(d, (n + 7L) / 8, s"the values of ${path}")
              BooleanColumn(
                pf,
                Array.tabulate(n)(i => (d.a(d.off + (i >> 3)) & (1 << (i & 7))) != 0),
                nulls
              )
            case T.Int(w, signed) =>
              val d = nextBuffer(n.toLong * (w / 8))
              need(d, n.toLong * (w / 8), s"the values of ${path}")
              val o = d.off
              w match
                case 8 =>
                  IntColumn(
                    pf,
                    Array.tabulate(n)(i =>
                      if signed then
                        d.a(o + i).toInt
                      else
                        d.a(o + i) & 0xff
                    ),
                    nulls
                  )
                case 16 =>
                  IntColumn(
                    pf,
                    Array.tabulate(n) { i =>
                      val x = (d.a(o + 2 * i) & 0xff) | ((d.a(o + 2 * i + 1) & 0xff) << 8)
                      if signed then
                        x.toShort.toInt
                      else
                        x
                    },
                    nulls
                  )
                case 32 =>
                  IntColumn(pf, Array.tabulate(n)(i => int32(d.a, o + 4 * i)), nulls)
                case _ =>
                  LongColumn(pf, Array.tabulate(n)(i => int64(d.a, o + 8 * i)), nulls)
            case T.FloatingPoint(16) =>
              val d    = nextBuffer(n * 2L)
              val data = copy(d, 0, sizeOf(n, 2, path), s"the values of ${path}")
              BinaryColumn(pf, Array.tabulate(n + 1)(_ * 2), data, nulls)
            case T.FloatingPoint(32) =>
              val d = nextBuffer(n * 4L)
              need(d, n * 4L, s"the values of ${path}")
              FloatColumn(
                pf,
                Array.tabulate(n)(i => java.lang.Float.intBitsToFloat(int32(d.a, d.off + 4 * i))),
                nulls
              )
            case T.FloatingPoint(_) =>
              val d = nextBuffer(n * 8L)
              need(d, n * 8L, s"the values of ${path}")
              DoubleColumn(
                pf,
                Array.tabulate(n)(i =>
                  java.lang.Double.longBitsToDouble(int64(d.a, d.off + 8 * i))
                ),
                nulls
              )
            case T.Utf8View | T.BinaryView =>
              views(pf, n, nulls, path)
            case T.Utf8 | T.Binary | T.LargeUtf8 | T.LargeBinary =>
              val large = tpe == T.LargeUtf8 || tpe == T.LargeBinary
              val w     =
                if large then
                  8L
                else
                  4L
              val (o, first) = offsets(nextBuffer((n + 1L) * w), n, large, path)
              val data       = copy(nextBuffer(first + o(n)), first, o(n), s"the values of ${path}")
              BinaryColumn(pf, o, data, nulls)
            case T.FixedSizeBinary(w) =>
              val d    = nextBuffer(n.toLong * w)
              val data = copy(d, 0, sizeOf(n, w, path), s"the values of ${path}")
              BinaryColumn(pf, Array.tabulate(n + 1)(_ * w), data, nulls)
            case T.Date32 | T.Time(ArrowTimeUnit.SECOND) | T.Time(ArrowTimeUnit.MILLISECOND) =>
              val d = nextBuffer(n * 4L)
              need(d, n * 4L, s"the values of ${path}")
              IntColumn(pf, Array.tabulate(n)(i => int32(d.a, d.off + 4 * i)), nulls)
            case T.Time(_) | T.Timestamp(_, _) | T.Duration(_) =>
              val d = nextBuffer(n * 8L)
              need(d, n * 8L, s"the values of ${path}")
              LongColumn(pf, Array.tabulate(n)(i => int64(d.a, d.off + 8 * i)), nulls)
            case T.Decimal(precision, _, w) =>
              val bytes = w / 8
              val d     = nextBuffer(n.toLong * bytes)
              need(d, n.toLong * bytes, s"the values of ${path}")
              if precision <= 18 then
                LongColumn(pf, Array.tabulate(n)(i => decimalLong(d, i, bytes, nulls, path)), nulls)
              else
                val data = new Array[Byte](sizeOf(n, bytes, path))
                var i    = 0
                while i < n do
                  var k = 0
                  while k < bytes do
                    data(i * bytes + k) = d.a(d.off + (i + 1) * bytes - 1 - k)
                    k += 1
                  i += 1
                BinaryColumn(pf, Array.tabulate(n + 1)(_ * bytes), data, nulls)
            case T.List =>
              val (o, first) = offsets(nextBuffer((n + 1L) * 4), n, large = false, path)
              val elem       = group(group(pf).children(0)).children(0)
              val child      = col(f.children(0), elem, s"${path}.${f.children(0).name}")
              if first + o(n) > child.size then
                corrupt(s"the offsets of ${path} reach past its ${child.size} elements")
              ListColumn(pf, o, slice(child, first.toInt, first.toInt + o(n)), nulls)
            case T.Map(_) =>
              val (o, first) = offsets(nextBuffer((n + 1L) * 4), n, large = false, path)
              val entries    = f.children(0)
              val kv         = group(group(pf).children(0))
              val (m, _)     = nextNode()
              nextBuffer((m + 7L) / 8) // the entries struct's validity: entries are never null
              val keys   = col(entries.children(0), kv.children(0), s"${path}.key")
              val values = col(entries.children(1), kv.children(1), s"${path}.value")
              if keys.size < m || values.size < m || first + o(n) > m then
                corrupt(s"the entries of ${path} are shorter than its offsets")
              val to = first.toInt + o(n)
              MapColumn(pf, o, slice(keys, first.toInt, to), slice(values, first.toInt, to), nulls)
            case T.Struct =>
              val children = f
                .children
                .zip(group(pf).children)
                .map { (c, cpf) =>
                  val v = col(c, cpf, s"${path}.${c.name}")
                  if v.size < n then
                    corrupt(s"field ${c.name} of ${path} has ${v.size} rows, not ${n}")
                  slice(v, 0, n)
                }
              StructColumn(pf, n, children, nulls)
            case other =>
              throw ArrowException(s"Cannot read Arrow column ${path}: ${other} is not supported")
          end match
      end match

    end col

    val columns = fields
      .zip(parquet)
      .map { (f, pf) =>
        val v = col(f, pf, f.name)
        if v.size != length then
          corrupt(s"column ${f.name} has ${v.size} rows in a batch of ${length}")
        v
      }
    if node != numNodes || buf != numBufs then
      corrupt(
        s"the record batch has ${numNodes} field nodes and ${numBufs} buffers; read ${node} and ${buf}"
      )
    if viewCols != numCounts then
      corrupt(s"the record batch has ${numCounts} variadic buffer counts; read ${viewCols}")
    ColumnBatch(length.toInt, columns)

  end decode

  private def sizeOf(n: Int, width: Int, path: String): Int =
    val size = n.toLong * width
    if size > ArrowReading.MaxBodyLength then
      throw ArrowException(s"Cannot read Arrow column ${path}: values over 2 GB in a batch")
    size.toInt

  /** A decimal of up to 18 digits as a long, checking wider values only sign-extend it */
  private def decimalLong(d: Buf, i: Int, bytes: Int, nulls: Array[Boolean], path: String): Long =
    val p = d.off + i * bytes
    if bytes == 4 then
      int32(d.a, p).toLong
    else
      val v    = int64(d.a, p)
      val sign = (v >> 63).toByte
      var k    = 8
      while k < bytes do
        if d.a(p + k) != sign && (nulls == null || !nulls(i)) then
          throw ArrowException(s"Cannot read Arrow column ${path}: row ${i} is over its precision")
        k += 1
      v

end BatchDecoder
