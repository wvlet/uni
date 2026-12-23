package wvlet.uni.cloud.arrow

import wvlet.uni.io.codec.Bytes
import wvlet.uni.cloud.arrow.ArrowPlan.*
import wvlet.uni.cloud.arrow.format.ArrowMessages
import wvlet.uni.cloud.arrow.format.Block
import wvlet.uni.cloud.arrow.format.BufferRef
import wvlet.uni.cloud.arrow.format.FieldNode
import wvlet.uni.io.codec.ByteBuf
import wvlet.uni.io.codec.Lz4Frame
import wvlet.uni.io.codec.ZstdCompressor
import wvlet.uni.cloud.parquet.ColumnBatch
import wvlet.uni.cloud.parquet.ColumnVector
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.LogicalValues
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.io.ByteReader
import wvlet.uni.cloud.parquet.writer.BatchShredder

import java.io.OutputStream
import scala.collection.mutable.ArrayBuffer

/**
  * Writes [[ColumnBatch]]es as an Arrow IPC stream or file. Each batch becomes one record batch.
  * The schema message goes out with the first batch (or at [[close]] when there is none), so a
  * schema the writer cannot map fails at creation, before any bytes are written.
  *
  * Each batch is checked and encoded in memory before any of its bytes are written, so when
  * [[write]] throws, the output holds only whole batches. A stream reader cannot tell such a stream
  * from a short result, so when a write fails, call [[abort]] (or fail the HTTP response) rather
  * than [[close]], which would end the stream normally.
  */
class ArrowWriter private[arrow] (
    out: OutputStream,
    parquetSchema: ParquetSchema,
    arrowSchema: Option[ArrowSchema],
    options: ArrowWriteOptions,
    fileFormat: Boolean
) extends AutoCloseable:
  private val plans: IndexedSeq[ArrowPlan] =
    val fromParquet = parquetSchema.fields.map(ArrowPlan.of(_, options.binaryAsString))
    arrowSchema match
      case Some(a) =>
        fromParquet.zip(a.fields).map(ArrowPlan.withArrow)
      case None =>
        fromParquet

  /** The Arrow schema of the output */
  val schema: ArrowSchema = ArrowSchema(
    plans.map(_.arrow),
    arrowSchema.map(_.metadata).getOrElse(Map.empty) ++ options.metadata
  )

  private val checker  = BatchShredder(parquetSchema, allowInt96 = true)
  private val encoder  = BatchEncoder(options)
  private val blocks   = ArrayBuffer.empty[Block]
  private var position = 0L
  private var started  = false
  private var closed   = false
  private var rows     = 0L

  /** The number of rows written so far */
  def numRows: Long = rows

  /** Writes one batch as one record batch; throws [[ArrowException]] when it does not fit */
  def write(batch: ColumnBatch): Unit =
    if closed then
      throw IllegalStateException("The Arrow writer is closed")
    val vectors =
      try
        checker.check(batch)
      catch
        case e: ParquetException =>
          throw ArrowException(e.getMessage, e)
    val (meta, body) = encoder.encode(plans, vectors, batch.numRows)
    start()
    writeMessage(meta, body)
    rows += batch.numRows

  def writeAll(batches: IterableOnce[ColumnBatch]): Unit = batches.iterator.foreach(write)

  /**
    * Writes the end-of-stream marker (and the footer for the file format), then closes the output
    */
  override def close(): Unit =
    if !closed then
      start()
      writeInt(-1)
      writeInt(0)
      if fileFormat then
        val footer = ArrowMessages.footer(schema, blocks)
        writeBytes(footer, footer.length)
        writeInt(footer.length)
        writeBytes(ArrowWriter.Magic, 6)
      closed = true
      out.close()

  /**
    * Closes the output without the end-of-stream marker or footer, after a failed write. The output
    * then reads as truncated in the file format; in the stream format, also fail the transport (for
    * example, the HTTP response), since stream readers accept a stream that ends between messages.
    */
  def abort(): Unit =
    if !closed then
      closed = true
      out.close()

  private def start(): Unit =
    if !started then
      started = true
      if fileFormat then
        writeBytes(ArrowWriter.Magic, 6)
        writeBytes(ArrowWriter.Zeros, 2)
      writeMessage(ArrowMessages.schemaMessage(schema), null)

  /**
    * Encapsulated message: continuation marker, metadata length, metadata, padding, body. The
    * padding puts the body on an alignment boundary of the output.
    */
  private def writeMessage(meta: Array[Byte], body: ByteBuf): Unit =
    val a      = options.alignment
    val offset = position
    val end    = (offset + 8 + meta.length + a - 1) & ~(a - 1).toLong
    val padded = (end - offset - 8).toInt
    writeInt(-1)
    writeInt(padded)
    writeBytes(meta, meta.length)
    writeBytes(ArrowWriter.Zeros, padded - meta.length)
    val bodyLength =
      if body == null then
        0
      else
        writeBytes(body.array, body.size)
        body.size
    if body != null then
      blocks += Block(offset, 8 + padded, bodyLength)

  private val intBuf = new Array[Byte](4)

  private def writeInt(v: Int): Unit =
    intBuf(0) = v.toByte
    intBuf(1) = (v >>> 8).toByte
    intBuf(2) = (v >>> 16).toByte
    intBuf(3) = (v >>> 24).toByte
    writeBytes(intBuf, 4)

  private def writeBytes(b: Array[Byte], n: Int): Unit =
    out.write(b, 0, n)
    position += n

end ArrowWriter

private[arrow] object ArrowWriter:
  val Magic: Array[Byte] = "ARROW1".getBytes(java.nio.charset.StandardCharsets.US_ASCII)
  val Zeros: Array[Byte] = new Array[Byte](64)

/** Turns checked vectors into a RecordBatch message and its body */
private[arrow] final class BatchEncoder(options: ArrowWriteOptions):
  private val alignMask = options.alignment - 1
  private val body      = ByteBuf(64 * 1024)
  private val scratch   = ByteBuf(64 * 1024)
  private val nodes     = ArrayBuffer.empty[FieldNode]
  private val buffers   = ArrayBuffer.empty[BufferRef]
  private val variadic  = ArrayBuffer.empty[Long]
  // Values widened or narrowed here, then copied into the body in bulk
  private val longChunk = new Array[Long](BatchEncoder.ChunkSize)
  private val intChunk  = new Array[Int](BatchEncoder.ChunkSize)

  private val codec =
    options.compression match
      case ArrowCompression.NONE =>
        -1
      case ArrowCompression.LZ4_FRAME =>
        ArrowMessages.CodecLz4Frame
      case ArrowCompression.ZSTD =>
        ArrowMessages.CodecZstd

  /** The metadata and the body (valid until the next call) of one batch */
  def encode(
      plans: IndexedSeq[ArrowPlan],
      vectors: Array[ColumnVector],
      n: Int
  ): (Array[Byte], ByteBuf) =
    body.reset()
    nodes.clear()
    buffers.clear()
    variadic.clear()
    var i = 0
    while i < plans.length do
      field(plans(i), vectors(i), n)
      i += 1
    val meta = ArrowMessages.recordBatchMessage(
      n.toLong,
      nodes,
      buffers,
      variadic,
      codec,
      body.size
    )
    (meta, body)

  private def fail(p: ArrowPlan, msg: String): Nothing =
    throw ArrowException(s"Cannot write column ${p.parquet.pathString} as Arrow: ${msg}")

  // Buffers

  private def pad(): Unit =
    while (body.size & alignMask) != 0 do
      body.writeByte(0)

  private def emptyBuffer(): Unit = buffers += BufferRef(body.size, 0)

  // Not inlined into `buffer`: a case class of another package referenced from an inline method
  // fails at run time with NoClassDefFoundError for the package
  private def endBuffer(start: Int): Unit =
    buffers += BufferRef(start, body.size - start)
    pad()

  /** Appends one buffer that `fill` writes, compressed when the options ask for it */
  private inline def buffer(inline fill: ByteBuf => Unit): Unit =
    if codec < 0 then
      val start = body.size
      fill(body)
      endBuffer(start)
    else
      scratch.reset()
      fill(scratch)
      compressed()

  private def compressed(): Unit =
    val n     = scratch.size
    val start = body.size
    if n > 0 then
      val c =
        if codec == ArrowMessages.CodecZstd then
          ZstdCompressor.compress(
            scratch.array,
            n,
            options.compressionLevel.getOrElse(ZstdCompressor.DefaultLevel)
          )
        else
          Lz4Frame.compress(scratch.array, 0, n)
      if c.length < n then
        body.writeLongLE(n.toLong)
        body.write(c)
      else
        // Stored uncompressed, as the -1 length says
        body.writeLongLE(-1L)
        body.write(scratch.array, 0, n)
    endBuffer(start)

  private def nullCount(nulls: Array[Boolean], n: Int): Int =
    if nulls == null then
      0
    else
      var c = 0
      var i = 0
      while i < n do
        if nulls(i) then
          c += 1
        i += 1
      c

  /** Adds the field node and the validity bitmap */
  private def validity(p: ArrowPlan, v: ColumnVector, n: Int): Unit =
    val nulls = v.nullFlags
    // Non-null fields may still flag rows under a null parent; those rows are hidden by the parent
    val count =
      if p.arrow.nullable then
        nullCount(nulls, n)
      else
        0
    nodes += FieldNode(n, count)
    if count == 0 then
      emptyBuffer()
    else
      buffer(b => BatchEncoder.bitmap(b, n, i => !nulls(i)))

  private def offsets(o: Array[Int], n: Int, base: Int): Unit = buffer { b =>
    if base == 0 then
      b.writeIntsLE(o, 0, n + 1)
    else
      ints(b, n + 1, o(_) - base)
  }

  /** `count` int32 values, computed into a chunk and copied in bulk */
  private inline def ints(b: ByteBuf, count: Int, inline value: Int => Int): Unit =
    var pos = BatchEncoder.reserve(b, count, 4)
    var i   = 0
    while i < count do
      val m = math.min(count - i, intChunk.length)
      var j = 0
      while j < m do
        intChunk(j) = value(i + j)
        j += 1
      b.setIntsLE(pos, intChunk, 0, m)
      pos += m * 4
      i += m

  /** `count` int64 values, computed into a chunk and copied in bulk */
  private inline def longs(b: ByteBuf, count: Int, inline value: Int => Long): Unit =
    var pos = BatchEncoder.reserve(b, count, 8)
    var i   = 0
    while i < count do
      val m = math.min(count - i, longChunk.length)
      var j = 0
      while j < m do
        longChunk(j) = value(i + j)
        j += 1
      b.setLongsLE(pos, longChunk, 0, m)
      pos += m * 8
      i += m

  /**
    * A 16-byte view per row: the length, then the value padded with zeros if it fits in 12 bytes,
    * or its first 4 bytes, buffer index 0, and its offset in the one data buffer
    */
  private def views(c: BinaryColumn, n: Int, nulls: Array[Boolean]): Unit =
    val inline              = BatchEncoder.InlineView
    def length(i: Int): Int =
      if nulls != null && nulls(i) then
        0
      else
        c.length(i)
    var hasData = false
    buffer { b =>
      var k          = BatchEncoder.reserve(b, n, 16)
      val a          = b.array
      var dataOffset = 0
      var i          = 0
      while i < n do
        val len = length(i)
        val off = c.offsets(i)
        Bytes.putIntLE(a, k, len)
        val head =
          if len <= inline then
            len
          else
            4
        var j = 0
        while j < head do
          a(k + 4 + j) = c.data(off + j)
          j += 1
        if len <= inline then
          while j < inline do
            a(k + 4 + j) = 0
            j += 1
        else
          Bytes.putIntLE(a, k + 8, 0)
          Bytes.putIntLE(a, k + 12, dataOffset)
          dataOffset += len
          hasData = true
        k += 16
        i += 1
    }
    if hasData then
      buffer { b =>
        var i = 0
        while i < n do
          val len = length(i)
          if len > inline then
            b.write(c.data, c.offsets(i), len)
          i += 1
      }
    variadic += (
      if hasData then
        1L
      else
        0L
    )

  end views

  /** Sign-extended little-endian values of `bytes` (16 or 32) bytes, copied in bulk by chunks */
  private inline def decimals(b: ByteBuf, n: Int, bytes: Int, inline value: Int => Long): Unit =
    val words = bytes / 8
    var pos   = BatchEncoder.reserve(b, n, bytes)
    val per   = longChunk.length / words
    var i     = 0
    while i < n do
      val m = math.min(n - i, per)
      var j = 0
      var k = 0
      while j < m do
        val v = value(i + j)
        longChunk(k) = v
        val sign = v >> 63
        var w    = 1
        while w < words do
          longChunk(k + w) = sign
          w += 1
        k += words
        j += 1
      b.setLongsLE(pos, longChunk, 0, k)
      pos += k * 8
      i += m

  private def field(p: ArrowPlan, v: ColumnVector, n: Int): Unit =
    p match
      case l: LeafPlan =>
        leaf(l, v, n)
      case l: ListPlan =>
        val lc = v.asInstanceOf[ListColumn]
        validity(p, v, n)
        offsets(lc.offsets, n, 0)
        field(l.element, lc.elements, lc.elements.size)
      case m: MapPlan =>
        val mc = v.asInstanceOf[MapColumn]
        validity(p, v, n)
        offsets(mc.offsets, n, 0)
        val size = mc.keys.size
        // The entries struct: never null
        nodes += FieldNode(size, 0)
        emptyBuffer()
        field(m.key, mc.keys, size)
        field(m.value, mc.values, size)
      case s: StructPlan =>
        val sc = v.asInstanceOf[StructColumn]
        validity(p, v, n)
        s.children
          .foreach { c =>
            val child = sc.children.find(_.name == c.parquet.name).get
            field(c, child, n)
          }

  private def leaf(p: LeafPlan, v: ColumnVector, n: Int): Unit =
    if p.leaf == Leaf.Null then
      // The null type has no buffers; every row is null
      nodes += FieldNode(n, n)
    else
      validity(p, v, n)
      // Also the rows a required field flags under a null parent, whose values are never read
      val nulls                          = v.nullFlags
      inline def isNull(i: Int): Boolean = nulls != null && nulls(i)

      def precision: Int =
        p.arrow.tpe match
          case ArrowType.Decimal(digits, _, _) =>
            digits
          case other =>
            fail(p, s"${other} is not a decimal")

      def overPrecision(i: Int, value: Any): Nothing = fail(
        p,
        s"row ${i} holds the unscaled value ${value}, which does not fit in ${p.arrow.tpe}"
      )

      // The precision also bounds the bytes: 9, 18, 38, and 76 digits fit in 4, 8, 16, and 32
      inline def checkPrecision(inline value: Int => Long): Unit =
        val digits = precision
        // Every Long has at most 19 digits
        if digits < 19 then
          val limit = java.math.BigInteger.TEN.pow(digits).longValue
          var i     = 0
          while i < n do
            val x = value(i)
            if (x >= limit || x <= -limit) && !isNull(i) then
              overPrecision(i, x)
            i += 1

      p.leaf match
        case Leaf.Null =>
        case Leaf.Bool =>
          val values = v.asInstanceOf[BooleanColumn].values
          buffer(b => BatchEncoder.bitmap(b, n, values(_)))
        case Leaf.FromInt(bytes, signed) =>
          val values = v.asInstanceOf[IntColumn].values
          if bytes == 4 then
            buffer(_.writeIntsLE(values, 0, n))
          else
            val bits = bytes * 8
            val lo   =
              if signed then
                -(1 << (bits - 1))
              else
                0
            val hi =
              if signed then
                (1 << (bits - 1)) - 1
              else
                (1 << bits) - 1
            var i = 0
            while i < n do
              val x = values(i)
              if (x < lo || x > hi) && !isNull(i) then
                fail(p, s"row ${i} holds ${x}, which does not fit in ${p.arrow.tpe}")
              i += 1
            buffer { b =>
              val start = BatchEncoder.reserve(b, n, bytes)
              val a     = b.array
              var i     = 0
              if bytes == 1 then
                while i < n do
                  a(start + i) = values(i).toByte
                  i += 1
              else
                var k = start
                while i < n do
                  val x = values(i)
                  a(k) = x.toByte
                  a(k + 1) = (x >>> 8).toByte
                  k += 2
                  i += 1
            }
          end if
        case Leaf.FromLong =>
          val values = v.asInstanceOf[LongColumn].values
          buffer(_.writeLongsLE(values, 0, n))
        case Leaf.Float =>
          val values = v.asInstanceOf[FloatColumn].values
          buffer(_.writeFloatsLE(values, 0, n))
        case Leaf.Double =>
          val values = v.asInstanceOf[DoubleColumn].values
          buffer(_.writeDoublesLE(values, 0, n))
        case Leaf.VarBinary =>
          val c    = v.asInstanceOf[BinaryColumn]
          val base = c.offsets(0)
          offsets(c.offsets, n, base)
          buffer(_.write(c.data, base, c.offsets(n) - base))
        case Leaf.LargeVarBinary =>
          val c    = v.asInstanceOf[BinaryColumn]
          val base = c.offsets(0)
          buffer(b => longs(b, n + 1, i => (c.offsets(i) - base).toLong))
          buffer(_.write(c.data, base, c.offsets(n) - base))
        case Leaf.BinaryView =>
          views(v.asInstanceOf[BinaryColumn], n, nulls)
        case Leaf.Fixed(width) =>
          val c       = v.asInstanceOf[BinaryColumn]
          var uniform = true
          var k       = 0
          while uniform && k < n do
            uniform = c.length(k) == width
            k += 1
          if uniform then
            // Every row has its bytes: copy them in one run
            buffer(_.write(c.data, c.offsets(0), width * n))
          else
            buffer { b =>
              var i = 0
              while i < n do
                if c.length(i) == width then
                  b.write(c.data, c.offsets(i), width)
                else
                  // A null row, or one under a null parent
                  b.write(BatchEncoder.zeros(width), 0, width)
                i += 1
            }
        case Leaf.Int96 =>
          val c     = v.asInstanceOf[BinaryColumn]
          val nanos = new Array[Long](n)
          var i     = 0
          while i < n do
            if c.length(i) != 12 && c.length(i) != 0 && !isNull(i) then
              fail(p, s"row ${i} has ${c.length(i)} bytes, but INT96 values have 12")
            if c.length(i) == 12 then
              val off = c.offsets(i)
              val nod = Bytes.longLE(c.data, off)
              val day = Bytes.intLE(c.data, off + 8).toLong
              try
                nanos(i) = Math.addExact(
                  Math.multiplyExact(day - LogicalValues.JulianEpochDay, 86400L * 1000000000L),
                  nod
                )
              catch
                case _: ArithmeticException if !isNull(i) =>
                  fail(p, s"row ${i} is outside the years 1677 to 2262 of timestamp(ns)")
                case _: ArithmeticException =>
            i += 1
          buffer(_.writeLongsLE(nanos, 0, n))
        case Leaf.Interval =>
          val c = v.asInstanceOf[BinaryColumn]
          buffer { b =>
            var k = BatchEncoder.reserve(b, n, 16)
            val a = b.array
            var i = 0
            while i < n do
              if c.length(i) == 12 then
                val off = c.offsets(i)
                Bytes.putIntLE(a, k, Bytes.intLE(c.data, off))
                Bytes.putIntLE(a, k + 4, Bytes.intLE(c.data, off + 4))
                Bytes.putLongLE(a, k + 8, (Bytes.intLE(c.data, off + 8) & 0xffffffffL) * 1000000L)
              else
                Bytes.putLongLE(a, k, 0L)
                Bytes.putLongLE(a, k + 8, 0L)
              k += 16
              i += 1
          }
        case Leaf.DecimalFromInt(bytes) =>
          val values = v.asInstanceOf[IntColumn].values
          checkPrecision(values(_).toLong)
          if bytes == 4 then
            buffer(_.writeIntsLE(values, 0, n))
          else
            buffer(b => decimals(b, n, bytes, values(_).toLong))
        case Leaf.DecimalFromLong(bytes) =>
          val values = v.asInstanceOf[LongColumn].values
          checkPrecision(values(_))
          if bytes == 4 then
            buffer(b => ints(b, n, values(_).toInt))
          else if bytes == 8 then
            buffer(_.writeLongsLE(values, 0, n))
          else
            buffer(b => decimals(b, n, bytes, values(_)))
        case Leaf.DecimalFromBinary(bytes) =>
          val c     = v.asInstanceOf[BinaryColumn]
          val limit = java.math.BigInteger.TEN.pow(precision)
          var i     = 0
          while i < n do
            if !isNull(i) && !BatchEncoder.isBelow(limit, c.data, c.offsets(i), c.length(i)) then
              overPrecision(i, BigInt(c.data.slice(c.offsets(i), c.offsets(i + 1))))
            i += 1
          buffer { b =>
            var k = BatchEncoder.reserve(b, n, bytes)
            val a = b.array
            var i = 0
            while i < n do
              BatchEncoder.putBigEndianDecimal(a, k, c.data, c.offsets(i), c.length(i), bytes)
              k += bytes
              i += 1
          }
      end match

  end leaf

end BatchEncoder

private[arrow] object BatchEncoder:
  /** Values per chunk of widened or narrowed values: 32 KiB of longs */
  final val ChunkSize = 4096

  /** The longest value stored in a view itself */
  final val InlineView = 12

  private val zeroBytes = new Array[Byte](16)

  def zeros(n: Int): Array[Byte] =
    if n <= zeroBytes.length then
      zeroBytes
    else
      new Array[Byte](n)

  /** Appends `count` values of `width` bytes to fill through `b.array`; returns where they start */
  def reserve(b: ByteBuf, count: Int, width: Int): Int =
    val bytes = count.toLong * width
    if bytes > Int.MaxValue then
      throw ArrowException(s"an Arrow buffer of ${bytes} bytes is over 2 GiB")
    b.reserve(bytes.toInt)

  /** A bitmap of n bits, least significant bit first */
  inline def bitmap(b: ByteBuf, n: Int, inline set: Int => Boolean): Unit =
    var k = b.reserve((n + 7) >>> 3)
    val a = b.array
    var i = 0
    while i < n do
      val m    = math.min(8, n - i)
      var bits = 0
      var j    = 0
      while j < m do
        if set(i + j) then
          bits |= 1 << j
        j += 1
      a(k) = bits.toByte
      k += 1
      i += 8

  /** Whether the absolute value of a big-endian two's complement value is below `limit` */
  def isBelow(limit: java.math.BigInteger, data: Array[Byte], off: Int, len: Int): Boolean =
    if len == 0 then
      true
    else
      // Leading bytes that only repeat the sign don't count
      val sign = data(off) >> 7
      val end  = off + len
      var k    = off
      while k < end - 1 && data(k) == sign && (data(k + 1) >> 7) == sign do
        k += 1
      // n bytes hold at most 2^(8n - 1), and `limit` is at least 2^(bitLength - 1)
      (end - k) * 8 < limit.bitLength ||
      java.math.BigInteger(data.slice(k, end)).abs.compareTo(limit) < 0

  /** A big-endian two's complement value as `bytes` little-endian bytes at a(k), sign-extended */
  def putBigEndianDecimal(
      a: Array[Byte],
      k: Int,
      data: Array[Byte],
      off: Int,
      len: Int,
      bytes: Int
  ): Unit =
    val n    = math.min(len, bytes)
    var i    = 0
    val last = off + len - 1
    while i < n do
      a(k + i) = data(last - i)
      i += 1
    val sign =
      if len > 0 && data(off) < 0 then
        -1.toByte
      else
        0.toByte
    while i < bytes do
      a(k + i) = sign
      i += 1

end BatchEncoder
