package wvlet.uni.cloud.plazma

import wvlet.uni.cloud.parquet.ColumnVector.BinaryColumn
import wvlet.uni.cloud.parquet.ColumnVector.BooleanColumn
import wvlet.uni.cloud.parquet.ColumnVector.DoubleColumn
import wvlet.uni.cloud.parquet.ColumnVector.LongColumn
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.cloud.parquet.format.TimeUnit
import wvlet.uni.io.codec.Bytes
import wvlet.uni.io.codec.WideCopy
import wvlet.uni.msgpack.impl.ByteArrayBuffer
import wvlet.uni.msgpack.spi.Code
import wvlet.uni.msgpack.spi.MessageException
import wvlet.uni.msgpack.spi.MessageFormat
import wvlet.uni.msgpack.spi.OffsetUnpacker
import wvlet.uni.msgpack.spi.ReadCursor
import wvlet.uni.msgpack.spi.ValueType

/**
  * The type of the values in an MPC1 column, found by [[MPC1Decoder.columnType]]. It names the
  * typed reader that decodes the column.
  */
enum MPC1ColumnType:
  /** Integers only: read with `readLongs` */
  case LONG

  /** Floats, or floats mixed with integers: read with `readDoubles` */
  case DOUBLE

  /** Booleans only: read with `readBooleans` */
  case BOOLEAN

  /** Strings only: read with `readStrings` */
  case STRING

  /** Binaries, or binaries mixed with strings: read with `readBinaries` */
  case BINARY

  /** MessagePack timestamps (extension type -1) only: read with `readTimestamps` */
  case TIMESTAMP

  /** No row has a value (every row is nil, or there are no rows); any typed reader reads it */
  case NIL

  /**
    * Arrays, maps, extension values other than timestamps, or mixed types: read with `readColumn`
    */
  case ANY

end MPC1ColumnType

/**
  * Decodes MPC1 column blocks (one MessagePack value per row, nil for rows without a value) into
  * unboxed column vectors, without building a MessagePack `Value` per row.
  *
  * MPC1 is schema-on-read: each reader reads the values of its type, and every other row, nil or a
  * value of another type, is null. A mismatched value never fails the read, so a query over a
  * column with a stray value keeps running. Two widenings are allowed: `decodeDoubles` reads
  * integers, and `decodeBinaries` reads strings as their UTF-8 bytes. An unsigned 64-bit integer
  * over `Long.MaxValue` is null for `decodeLongs`, as is a timestamp out of the range of its unit
  * for `decodeTimestamps`. [[columnType]] tells which reader keeps every value. Only a corrupt
  * block (truncated, or holding the never-used byte 0xc1) fails, with an [[MPC1Exception]].
  *
  * The vectors are Parquet [[wvlet.uni.cloud.parquet.ColumnVector]]s of an optional field named
  * after the column, so they work with code that reads Parquet column batches. Their `nullFlags` is
  * null when no row is nil.
  *
  * [[MPC1File]] wraps these functions by column name. Use them directly to decompress a block once
  * (`MPC1File.readColumnBlock`), probe it, then decode it.
  */
object MPC1Decoder:

  private inline val TypeInt   = 1
  private inline val TypeFloat = 2
  private inline val TypeBool  = 4
  private inline val TypeStr   = 8
  private inline val TypeBin   = 16
  private inline val TypeTime  = 32

  private inline val InitialCapacity = 1024

  /** Finds the type of a column block by reading only the format of each value */
  def columnType(block: Array[Byte]): MPC1ColumnType =
    corrupt(""):
      val cursor = newCursor(block)
      var seen   = 0
      var other  = false
      while !other && cursor.position < block.length do
        val b = cursor.peekByte
        MessageFormat.of(b).valueType match
          case ValueType.NIL     =>
          case ValueType.INTEGER =>
            seen |= TypeInt
          case ValueType.FLOAT =>
            seen |= TypeFloat
          case ValueType.BOOLEAN =>
            seen |= TypeBool
          case ValueType.STRING =>
            seen |= TypeStr
          case ValueType.BINARY =>
            seen |= TypeBin
          case ValueType.EXTENSION if isTimestamp(cursor) =>
            seen |= TypeTime
          case _ =>
            other = true
        if !other then
          OffsetUnpacker.skipValue(cursor)
          cursor.proceedCursor
      if other then
        MPC1ColumnType.ANY
      else if seen == 0 then
        MPC1ColumnType.NIL
      else if seen == TypeInt then
        MPC1ColumnType.LONG
      else if (seen & ~(TypeInt | TypeFloat)) == 0 then
        MPC1ColumnType.DOUBLE
      else if seen == TypeBool then
        MPC1ColumnType.BOOLEAN
      else if seen == TypeStr then
        MPC1ColumnType.STRING
      else if seen == TypeTime then
        MPC1ColumnType.TIMESTAMP
      else if (seen & ~(TypeStr | TypeBin)) == 0 then
        MPC1ColumnType.BINARY
      else
        MPC1ColumnType.ANY

  end columnType

  /** Decodes integers as longs */
  def decodeLongs(name: String, block: Array[Byte], columnIndex: Int = 0): LongColumn = decodeLongs(
    name,
    block,
    columnIndex,
    0
  )

  // In the decoders below, `rows` is the expected number of rows, or 0 when it is not known. It
  // sizes the arrays, and a wrong one costs only memory. The inner loops read the usual formats
  // from the block, and leave the rest, and the last bytes of the block, to the cursor, which
  // checks every range.

  private[plazma] def decodeLongs(
      name: String,
      block: Array[Byte],
      columnIndex: Int,
      rows: Int
  ): LongColumn =
    corrupt(name):
      val cursor = newCursor(block)
      val nulls  = Nulls(math.min(rows, block.length))
      val end    = block.length
      var values = new Array[Long](capacity(block, rows))
      var n      = 0
      var pos    = 0
      while pos < end do
        if n == values.length then
          values = java.util.Arrays.copyOf(values, grownCapacity(n, pos, end))
        // A format byte and the 8 bytes after it are inside the block
        val last = end - 9
        val size = values.length
        var fast = true
        while fast && pos <= last && n < size do
          val b = block(pos)
          if b >= -32 then
            // A fixint is its own value
            values(n) = b
            n += 1
            pos += 1
          else
            // 0 to 3 for UINT8 to UINT64, 4 to 7 for INT8 to INT64
            val k = b - Code.UINT8
            if k >= 0 && k < 8 then
              val width = 1 << (k & 3)
              val word  = wordBE(block, pos + 1)
              val shift = 64 - (width << 3)
              if k >= 4 then
                values(n) = word >> shift
              else if k == 3 && word < 0 then
                // Over Long.MaxValue
                nulls.set(n)
              else
                values(n) = word >>> shift
              n += 1
              pos += 1 + width
            else if b == Code.NIL then
              nulls.set(n)
              n += 1
              pos += 1
            else
              fast = false
        if pos < end && n < values.length then
          cursor.position = pos
          val b = cursor.peekByte
          if b == Code.UINT64 then
            cursor.skipBytes(1)
            val v = cursor.readLong
            if v < 0 then
              nulls.set(n)
            else
              values(n) = v
          else if MessageFormat.of(b).valueType == ValueType.INTEGER then
            values(n) = OffsetUnpacker.unpackLong(cursor)
          else
            // nil or a value of another type
            OffsetUnpacker.skipValue(cursor)
            nulls.set(n)
          cursor.proceedCursor
          pos = cursor.position
          n += 1
      end while
      LongColumn(
        field(name, PhysicalType.INT64, None, columnIndex),
        trim(values, n),
        nulls.result(n)
      )

  end decodeLongs

  /**
    * Decodes MessagePack timestamps as `unit`s since the epoch, rounded down. A column of
    * nanoseconds holds the years 1678 to 2261; a timestamp out of the range of `unit` is null.
    */
  def decodeTimestamps(
      name: String,
      block: Array[Byte],
      unit: TimeUnit = TimeUnit.NANOS,
      columnIndex: Int = 0
  ): LongColumn = decodeTimestamps(name, block, unit, columnIndex, 0)

  private[plazma] def decodeTimestamps(
      name: String,
      block: Array[Byte],
      unit: TimeUnit,
      columnIndex: Int,
      rows: Int
  ): LongColumn =
    val perSecond: Long =
      unit match
        case TimeUnit.MILLIS =>
          1000L
        case TimeUnit.MICROS =>
          1000000L
        case TimeUnit.NANOS =>
          1000000000L
    val nanosPer   = 1000000000L / perSecond
    val maxSeconds = Long.MaxValue / perSecond
    corrupt(name):
      val cursor = newCursor(block)
      val nulls  = Nulls(math.min(rows, block.length))
      var values = new Array[Long](capacity(block, rows))
      var n      = 0
      while cursor.position < block.length do
        if n == values.length then
          values = java.util.Arrays.copyOf(values, grownCapacity(n, cursor.position, block.length))
        if MessageFormat.of(cursor.peekByte).valueType == ValueType.EXTENSION && isTimestamp(cursor)
        then
          // Read without an Instant, whose range is smaller than the format's
          var seconds = 0L
          var nanos   = 0L
          OffsetUnpacker.unpackExtTypeHeader(cursor).byteLength match
            case 4 =>
              seconds = cursor.readInt & 0xffffffffL
            case 8 =>
              val v = cursor.readLong
              seconds = v & 0x3ffffffffL
              nanos = v >>> 34
            case _ =>
              nanos = cursor.readInt & 0xffffffffL
              seconds = cursor.readLong
          // Leaves out the seconds at the ends of the range, which fit only in part, and has room
          // for the few seconds that an oversized nanosecond field can hold
          if seconds <= -maxSeconds || seconds >= maxSeconds - 4 then
            nulls.set(n)
          else
            values(n) = seconds * perSecond + nanos / nanosPer
        else
          OffsetUnpacker.skipValue(cursor)
          nulls.set(n)
        cursor.proceedCursor
        n += 1
      LongColumn(
        field(name, PhysicalType.INT64, Some(LogicalType.Timestamp(true, unit)), columnIndex),
        trim(values, n),
        nulls.result(n)
      )

  end decodeTimestamps

  /** Whether the extension value at the cursor, which stays there, is a well-formed timestamp */
  private def isTimestamp(cursor: ReadCursor): Boolean =
    val at     = ReadCursor(cursor.buf, cursor.position)
    val header = OffsetUnpacker.unpackExtTypeHeader(at)
    header.extType == Code.EXT_TIMESTAMP &&
    (header.byteLength == 4 || header.byteLength == 8 || header.byteLength == 12)

  /** Decodes floats and integers as doubles */
  def decodeDoubles(name: String, block: Array[Byte], columnIndex: Int = 0): DoubleColumn =
    decodeDoubles(name, block, columnIndex, 0)

  private[plazma] def decodeDoubles(
      name: String,
      block: Array[Byte],
      columnIndex: Int,
      rows: Int
  ): DoubleColumn =
    corrupt(name):
      val cursor = newCursor(block)
      val nulls  = Nulls(math.min(rows, block.length))
      val end    = block.length
      var values = new Array[Double](capacity(block, rows))
      var n      = 0
      var pos    = 0
      while pos < end do
        if n == values.length then
          values = java.util.Arrays.copyOf(values, grownCapacity(n, pos, end))
        val last = end - 9
        val size = values.length
        var fast = true
        while fast && pos <= last && n < size do
          val b = block(pos)
          if b == Code.FLOAT64 then
            values(n) = java.lang.Double.longBitsToDouble(wordBE(block, pos + 1))
            n += 1
            pos += 9
          else if b == Code.NIL then
            nulls.set(n)
            n += 1
            pos += 1
          else
            fast = false
        if pos < end && n < values.length then
          cursor.position = pos
          val b = cursor.peekByte
          if b == Code.FLOAT64 || b == Code.FLOAT32 then
            values(n) = OffsetUnpacker.unpackDouble(cursor)
          else if b == Code.UINT64 then
            cursor.skipBytes(1)
            values(n) = unsignedToDouble(cursor.readLong)
          else if MessageFormat.of(b).valueType == ValueType.INTEGER then
            values(n) = OffsetUnpacker.unpackLong(cursor).toDouble
          else
            // nil or a value of another type
            OffsetUnpacker.skipValue(cursor)
            nulls.set(n)
          cursor.proceedCursor
          pos = cursor.position
          n += 1
      end while
      DoubleColumn(
        field(name, PhysicalType.DOUBLE, None, columnIndex),
        trim(values, n),
        nulls.result(n)
      )

  end decodeDoubles

  def decodeBooleans(name: String, block: Array[Byte], columnIndex: Int = 0): BooleanColumn =
    corrupt(name):
      val cursor = newCursor(block)
      val nulls  = Nulls()
      // Every value takes at least one byte, so the block size bounds the row count
      val values = new Array[Boolean](block.length)
      var n      = 0
      while cursor.position < block.length do
        val b = cursor.peekByte
        if b == Code.TRUE then
          cursor.skipBytes(1)
          values(n) = true
        else if b == Code.FALSE then
          cursor.skipBytes(1)
        else
          // nil or a value of another type
          OffsetUnpacker.skipValue(cursor)
          nulls.set(n)
        cursor.proceedCursor
        n += 1
      BooleanColumn(
        field(name, PhysicalType.BOOLEAN, None, columnIndex),
        trim(values, n),
        nulls.result(n)
      )

  end decodeBooleans

  /** Decodes strings into a column of UTF-8 bytes whose `getString` returns each row */
  def decodeStrings(name: String, block: Array[Byte], columnIndex: Int = 0): BinaryColumn =
    decodeRaw(name, block, acceptBinary = false, columnIndex, 0)

  /** Decodes binaries, and strings as their UTF-8 bytes */
  def decodeBinaries(name: String, block: Array[Byte], columnIndex: Int = 0): BinaryColumn =
    decodeRaw(name, block, acceptBinary = true, columnIndex, 0)

  private[plazma] def decodeRaw(
      name: String,
      block: Array[Byte],
      acceptBinary: Boolean,
      columnIndex: Int,
      rows: Int
  ): BinaryColumn =
    corrupt(name):
      val cursor  = newCursor(block)
      val nulls   = Nulls(math.min(rows, block.length))
      val end     = block.length
      var offsets = new Array[Int](capacity(block, rows) + 1)
      // Payloads are part of the block, and every value has at least one byte besides its payload
      var data = new Array[Byte](math.max(0, end - rows))
      var size = 0
      var n    = 0
      var pos  = 0
      while pos < end do
        if n + 1 == offsets.length then
          offsets = java.util.Arrays.copyOf(offsets, grownCapacity(n, pos, end) + 1)
        val maxRows = offsets.length - 1
        var fast    = true
        // The second byte of a value, the length of a STR8, is inside the block
        while fast && pos < end - 1 && n < maxRows do
          val b = block(pos)
          // The bytes of the header, or 0 for another format
          val header =
            if (b & 0xe0) == 0xa0 then
              1
            else if b == Code.STR8 then
              2
            else
              0
          if header > 0 then
            val len =
              if header == 1 then
                b & 0x1f
              else
                block(pos + 1) & 0xff
            val from = pos + header
            if len <= end - from && len <= data.length - size then
              WideCopy.literal(block, from, data, size, len, data.length)
              size += len
              pos = from + len
              n += 1
              offsets(n) = size
            else
              fast = false
          else if b == Code.NIL then
            nulls.set(n)
            n += 1
            offsets(n) = size
            pos += 1
          else
            fast = false
        end while
        if pos < end && n < maxRows then
          cursor.position = pos
          val vt = MessageFormat.of(cursor.peekByte).valueType
          if vt == ValueType.STRING || (acceptBinary && vt == ValueType.BINARY) then
            val len = OffsetUnpacker.unpackRawStringHeader(cursor)
            if len > data.length - size && len <= cursor.remaining then
              // The column has fewer rows than expected
              data = java.util.Arrays.copyOf(data, end)
            cursor.readBytes(len, data, size)
            size += len
          else
            // nil or a value of another type
            OffsetUnpacker.skipValue(cursor)
            nulls.set(n)
          cursor.proceedCursor
          pos = cursor.position
          n += 1
          offsets(n) = size
      end while

      val logicalType =
        if acceptBinary then
          None
        else
          Some(LogicalType.String)
      BinaryColumn(
        field(name, PhysicalType.BYTE_ARRAY, logicalType, columnIndex),
        trim(offsets, n + 1),
        trim(data, size),
        nulls.result(n),
        binaryAsString = !acceptBinary
      )

  end decodeRaw

  private def newCursor(block: Array[Byte]): ReadCursor = ReadCursor(
    ByteArrayBuffer.fromArray(block, 0, block.length),
    0
  )

  // Every value takes at least one byte, so the block size bounds the row count
  private def capacity(block: Array[Byte], rows: Int = 0): Int = math.min(
    block.length,
    if rows > 0 then
      rows
    else
      InitialCapacity
  )

  /**
    * The capacity for a column whose first `n` rows fill the first `pos` of `end` bytes: what the
    * rows so far predict and a little more, at most 8 times as many, since the first rows may be
    * shorter than the rest
    */
  private def grownCapacity(n: Int, pos: Int, end: Int): Int =
    val left      = end - pos
    val predicted = (n.toDouble * left / pos * 1.05).toLong + 16
    // Each row left takes at least one byte
    (n + math.min(math.min(math.max(predicted, n / 2L), n * 7L), left.toLong)).toInt

  /** The big-endian long at `b(i)`; `b(i)` to `b(i + 7)` must be inside the array */
  private def wordBE(b: Array[Byte], i: Int): Long = java.lang.Long.reverseBytes(Bytes.wordLE(b, i))

  private def trim(a: Array[Long], n: Int): Array[Long] =
    if a.length == n then
      a
    else
      java.util.Arrays.copyOf(a, n)

  private def trim(a: Array[Double], n: Int): Array[Double] =
    if a.length == n then
      a
    else
      java.util.Arrays.copyOf(a, n)

  private def trim(a: Array[Boolean], n: Int): Array[Boolean] =
    if a.length == n then
      a
    else
      java.util.Arrays.copyOf(a, n)

  private def trim(a: Array[Int], n: Int): Array[Int] =
    if a.length == n then
      a
    else
      java.util.Arrays.copyOf(a, n)

  private def trim(a: Array[Byte], n: Int): Array[Byte] =
    if a.length == n then
      a
    else
      java.util.Arrays.copyOf(a, n)

  private def field(
      name: String,
      physicalType: PhysicalType,
      logicalType: Option[LogicalType],
      columnIndex: Int
  ): ParquetField.Primitive = ParquetField.Primitive(
    name = name,
    repetition = Repetition.OPTIONAL,
    physicalType = physicalType,
    typeLength = 0,
    logicalType = logicalType,
    path = Seq(name),
    maxDefinitionLevel = 1,
    maxRepetitionLevel = 0,
    columnIndex = columnIndex
  )

  /** Runs `body`, reporting a malformed value of column `name` as MPC1Exception */
  private[plazma] def corrupt[A](name: String)(body: => A): A =
    try
      body
    catch
      case e: MessageException =>
        val in =
          if name.isEmpty then
            ""
          else
            s" in column ${name}"
        throw MPC1Exception(s"Corrupt MPC1 data${in}: ${e.getMessage}", e)

  // Code.UINT64 values over Long.MaxValue are negative as a signed long
  private def unsignedToDouble(v: Long): Double =
    if v >= 0 then
      v.toDouble
    else
      // The dropped bit stays in the lowest one, since it can decide the rounding
      ((v >>> 1) | (v & 1L)).toDouble * 2.0

  /** Null flags by row, allocated at the first nil for the expected number of rows (0: unknown) */
  private class Nulls(rows: Int = 0):
    private var flags: Array[Boolean] = null

    def set(row: Int): Unit =
      if flags == null then
        flags = new Array[Boolean](math.max(math.max(InitialCapacity, rows), row + 1))
      else if row >= flags.length then
        flags = java.util.Arrays.copyOf(flags, math.max(flags.length * 2, row + 1))
      flags(row) = true

    def result(numRows: Int): Array[Boolean] =
      if flags == null then
        null
      else if flags.length == numRows then
        flags
      else
        java.util.Arrays.copyOf(flags, numRows)

end MPC1Decoder
