package wvlet.uni.cloud.parquet.writer

import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.ParquetWriteOptions
import wvlet.uni.cloud.parquet.codec.Compressors
import wvlet.uni.cloud.parquet.column.BinaryBuffer
import wvlet.uni.cloud.parquet.encoding.BitPacking
import wvlet.uni.cloud.parquet.encoding.RleEncoder
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.io.CRC32
import wvlet.uni.io.codec.ByteBuf
import wvlet.uni.cloud.parquet.io.IntBuf

import scala.collection.mutable

/** Counts the bytes written to an output stream, for the offsets in the footer */
private[parquet] final class CountingOutput(out: java.io.OutputStream):
  private var pos = 0L

  def position: Long = pos

  def write(b: Array[Byte]): Unit = write(b, 0, b.length)

  def write(b: Array[Byte], off: Int, len: Int): Unit =
    out.write(b, off, len)
    pos += len

  def flush(): Unit = out.flush()
  def close(): Unit = out.close()

  /** Discards the output after a failure: an object upload is aborted, other streams closed */
  def abort(): Unit =
    out match
      case o: wvlet.uni.cloud.storage.ObjectOutputStream =>
        o.abort()
      case _ =>
        out.close()

/**
  * Buffers the pages of one leaf column for the current row group. Values arrive with their
  * repetition and definition levels; a page is closed at a row boundary once it reaches the page
  * size. Values are dictionary-encoded until the dictionary grows past its limit, then PLAIN for
  * the rest of the row group. After the first [[ColumnWriter.DictCheckValues]] values of a row
  * group, a dictionary that is no smaller than PLAIN would be (dictionary page plus bit-packed
  * indices against the raw values) is dropped too, as parquet-java does at its first page: such a
  * column has too many distinct values for the dictionary to pay off, and looking each value up
  * costs time. When the dictionary would pay off over more values, it is on trial instead: each
  * page is encoded both ways when it closes, and written with the dictionary only if that is
  * smaller, with the entries it adds. A dictionary dropped before any dictionary-encoded page is
  * closed leaves no trace: the buffered values are rewritten as PLAIN, so the chunk has no
  * dictionary page.
  */
private[parquet] final class ColumnWriter(
    val field: ParquetField.Primitive,
    options: ParquetWriteOptions
):
  private val codec       = options.compression
  private val level       = options.compressionLevel
  private val maxRep      = field.maxRepetitionLevel
  private val maxDef      = field.maxDefinitionLevel
  private val physical    = field.physicalType
  private val canUseDict  = options.dictionaryEnabled && physical != PhysicalType.BOOLEAN
  private val stats       = ColumnStats(field)
  private val repLevels   = IntBuf()
  private val defLevels   = IntBuf()
  private val dictIndices = IntBuf()
  private val plainValues = ByteBuf()
  private val boolValues  = IntBuf()

  // Dictionary state for the current row group. `dictBytes` is the PLAIN-encoded dictionary page.
  private var useDict   = canUseDict
  private val dictBytes = ByteBuf()
  private val longDict  =
    physical match
      case PhysicalType.BYTE_ARRAY | PhysicalType.FIXED_LEN_BYTE_ARRAY =>
        null
      case _ =>
        LongDictionary()

  private val bytesDict =
    physical match
      case PhysicalType.BYTE_ARRAY =>
        BytesDictionary(dictBytes, lengthPrefix = true)
      case PhysicalType.FIXED_LEN_BYTE_ARRAY =>
        BytesDictionary(dictBytes, lengthPrefix = false)
      case _ =>
        null

  // The writer's dictionary index of each entry of `remapFor`, a reader's dictionary, or -1 until a
  // row uses the entry. Valid for the current row group only, while `useDict` holds.
  private var remapFor: BinaryBuffer = null
  private var remap: Array[Int]      = null

  // Values added through the dictionary in this row group, and their PLAIN size, for the check
  private var dictValues  = 0
  private var dictRaw     = 0L
  private var dictChecked = false

  // Whether each page decides between the dictionary and PLAIN when it closes. An open page counts as
  // PLAIN values, so the trial doesn't move the boundaries of pages and row groups.
  private var onTrial = false

  // The dictionary that the closed pages of a trial use: its page, entries, and their bytes.
  // `trialRaw` is `dictRaw` when the open page started.
  private var trialPage: ColumnWriter.EncodedPage = null
  private var trialEntries                        = 0
  private var trialBytes                          = 0
  private var trialRaw                            = 0L

  private def dictionarySize: Int =
    if longDict != null then
      longDict.size
    else
      bytesDict.size

  // Closed pages of the current row group, each a page header followed by the compressed body
  private val pages            = mutable.ArrayBuffer.empty[Array[Byte]]
  private var pagesSize        = 0L
  private var uncompressedSize = 0L
  private var pageValues       = 0
  private var chunkValues      = 0L
  private var usedPlainPage    = false
  private var usedDictPage     = false

  private inline def levels(repLevel: Int, defLevel: Int): Unit =
    if maxRep > 0 then
      repLevels.add(repLevel)
    if maxDef > 0 then
      defLevels.add(defLevel)
    pageValues += 1

  // The typed appends below take a non-null value, at the column's maximum definition level. The
  // caller calls the one of the column's physical type.

  /** Adds a null (or an empty list) at a definition level below the maximum */
  def addNull(repLevel: Int, defLevel: Int): Unit =
    levels(repLevel, defLevel)
    stats.addNull()

  def addInt(repLevel: Int, v: Int): Unit =
    levels(repLevel, maxDef)
    stats.addInt(v)
    if useDict then
      val idx = longDict.indexOf(v.toLong)
      if longDict.added then
        dictBytes.writeIntLE(v)
      dictIndices.add(idx)
      dictValues += 1
      dictRaw += 4
    else
      plainValues.writeIntLE(v)

  def addLong(repLevel: Int, v: Long): Unit =
    levels(repLevel, maxDef)
    stats.addLong(v)
    if useDict then
      val idx = longDict.indexOf(v)
      if longDict.added then
        dictBytes.writeLongLE(v)
      dictIndices.add(idx)
      dictValues += 1
      dictRaw += 8
    else
      plainValues.writeLongLE(v)

  // Floating-point values are keyed by their bits, so NaN and -0.0 get their own entries
  def addFloat(repLevel: Int, v: Float): Unit =
    levels(repLevel, maxDef)
    stats.addDouble(v.toDouble)
    val bits = java.lang.Float.floatToRawIntBits(v)
    if useDict then
      val idx = longDict.indexOf(bits.toLong)
      if longDict.added then
        dictBytes.writeIntLE(bits)
      dictIndices.add(idx)
      dictValues += 1
      dictRaw += 4
    else
      plainValues.writeIntLE(bits)

  def addDouble(repLevel: Int, v: Double): Unit =
    levels(repLevel, maxDef)
    stats.addDouble(v)
    val bits = java.lang.Double.doubleToRawLongBits(v)
    if useDict then
      val idx = longDict.indexOf(bits)
      if longDict.added then
        dictBytes.writeLongLE(bits)
      dictIndices.add(idx)
      dictValues += 1
      dictRaw += 8
    else
      plainValues.writeLongLE(bits)

  /** Booleans are never dictionary-encoded */
  def addBoolean(repLevel: Int, v: Boolean): Unit =
    levels(repLevel, maxDef)
    stats.addBoolean(v)
    boolValues.add(
      if v then
        1
      else
        0
    )

  /** BYTE_ARRAY and FIXED_LEN_BYTE_ARRAY values: `src[off, off + len)` */
  def addBytes(repLevel: Int, src: Array[Byte], off: Int, len: Int): Unit =
    levels(repLevel, maxDef)
    if useDict then
      dictIndices.add(bytesDict.indexOf(src, off, len))
      // A value already in the dictionary cannot change min or max
      if bytesDict.added then
        stats.addBytes(src, off, len)
      countDictBytes(len)
    else
      stats.addBytes(src, off, len)
      if physical == PhysicalType.BYTE_ARRAY then
        plainValues.writeIntLE(len)
      plainValues.write(src, off, len)

  /**
    * A BYTE_ARRAY or FIXED_LEN_BYTE_ARRAY value that is entry `entry` of `dict`, the dictionary a
    * reader decoded it from. Each entry is looked up in the writer's dictionary once per row group;
    * later rows with the same entry skip the hash and the probe. Their bytes are still compared
    * with the writer's entry, since a caller may have edited a read vector's data before writing
    * it.
    */
  def addDictBytes(
      repLevel: Int,
      src: Array[Byte],
      off: Int,
      len: Int,
      dict: BinaryBuffer,
      entry: Int
  ): Unit =
    if !useDict then
      addBytes(repLevel, src, off, len)
    else
      levels(repLevel, maxDef)
      if remapFor ne dict then
        useRemap(dict)
      val known = remap(entry)
      countDictBytes(len)
      if known >= 0 && bytesDict.same(known, src, off, len) then
        dictIndices.add(known)
      else
        val idx = bytesDict.indexOf(src, off, len)
        // A value already in the dictionary cannot change min or max
        if bytesDict.added then
          stats.addBytes(src, off, len)
        if known < 0 then
          remap(entry) = idx
        dictIndices.add(idx)

  private inline def countDictBytes(len: Int): Unit =
    dictValues += 1
    dictRaw += (
      if physical == PhysicalType.BYTE_ARRAY then
        len + 4
      else
        len
    )

  private def useRemap(dict: BinaryBuffer): Unit =
    if remap == null || remap.length < dict.size then
      remap = new Array[Int](dict.size)
    java.util.Arrays.fill(remap, 0, dict.size, -1)
    remapFor = dict

  /** Called after each row: closes the page when it is full */
  def endRow(): Unit =
    if useDict && (
        dictBytes.size > options.dictionaryPageSize ||
          (!dictChecked && dictValues >= ColumnWriter.DictCheckValues && !keepsDictionary)
      )
    then
      dropDictionary()
    else if currentPageSize >= options.pageSize then
      flushPage()

  /** Writes the rest of the row group as PLAIN */
  private def dropDictionary(): Unit =
    if canRewriteAsPlain then
      rewriteAsPlain()
      forgetDictionary()
    else
      // Keep the pages written so far
      flushPage()
      useDict = false
      onTrial = false

  /** Whether no page went out dictionary-encoded, so the open page's values can become PLAIN */
  private def canRewriteAsPlain: Boolean = !usedDictPage && physical != PhysicalType.INT96

  private def forgetDictionary(): Unit =
    useDict = false
    onTrial = false
    remapFor = null
    if longDict != null then
      longDict.clear()
    else
      bytesDict.clear()
    dictBytes.reset()

  private def rewriteAsPlain(): Unit =
    val d = dictBytes.array
    var i = 0
    physical match
      case PhysicalType.BYTE_ARRAY | PhysicalType.FIXED_LEN_BYTE_ARRAY =>
        val prefix = physical == PhysicalType.BYTE_ARRAY
        while i < dictIndices.size do
          val e   = dictIndices(i)
          val len = bytesDict.lengthOf(e)
          if prefix then
            plainValues.writeIntLE(len)
          plainValues.write(d, bytesDict.offsetOf(e), len)
          i += 1
      case _ =>
        // Fixed-width entries, in index order
        val width =
          physical match
            case PhysicalType.INT64 | PhysicalType.DOUBLE =>
              8
            case _ =>
              4
        while i < dictIndices.size do
          plainValues.write(d, dictIndices(i) * width, width)
          i += 1
    dictIndices.reset()

  /** Checks the dictionary once a row group: keeps it, or puts it on trial, when it can pay off */
  private def keepsDictionary: Boolean =
    dictChecked = true
    dictionaryPays(dictValues, dictionarySize) || {
      onTrial =
        canRewriteAsPlain && {
          val distinct = ColumnWriter.expectedDistinct(
            dictValues,
            dictionarySize,
            ColumnWriter.DictTrialValues
          )
          dictionaryPays(ColumnWriter.DictTrialValues, distinct)
        }
      onTrial
    }

  /** Whether a dictionary of `distinct` values as large as those so far is smaller than PLAIN */
  private def dictionaryPays(values: Int, distinct: Int): Boolean =
    val bitWidth  = math.max(1, BitPacking.bitWidthOf(distinct - 1))
    val dictSize  = dictBytes.size.toDouble / dictionarySize * distinct
    val plainSize = dictRaw.toDouble / dictValues * values
    dictSize <= options.dictionaryPageSize && dictSize + values.toDouble * bitWidth / 8 < plainSize

  private def currentPageSize: Long =
    val values: Long =
      if onTrial then
        dictRaw - trialRaw
      else if useDict then
        dictIndices.size.toLong * 4
      else
        plainValues.size + boolValues.size / 8
    values + (repLevels.size + defLevels.size).toLong / 2

  /** Bytes buffered for the current row group */
  def bufferedSize: Long =
    val dictionary =
      if onTrial then
        trialBytes
      else if dictPage != null then
        dictPage.bytes.length
      else
        dictBytes.size
    pagesSize + currentPageSize + dictionary

  private def flushPage(): Unit =
    if pageValues > 0 then
      if onTrial then
        decideTrial()
      else
        addDataPage(encodePage())
      chunkValues += pageValues
      pageValues = 0
      repLevels.reset()
      defLevels.reset()
      dictIndices.reset()
      plainValues.reset()
      boolValues.reset()

  /** Writes the open page with the dictionary or as PLAIN, whichever adds less to the chunk */
  private def decideTrial(): Unit =
    if dictIndices.size == 0 then
      // Only nulls: the page says nothing about the dictionary
      useDict = false
      addDataPage(encodePage())
      useDict = true
    else
      val withDictionary = encodePage()
      val dictionary     = finalDictionary
      val entries        = dictionarySize
      val added          =
        if trialPage == null then
          dictionary.bytes.length
        else
          dictionary.bytes.length - trialPage.bytes.length
      rewriteAsPlain()
      useDict = false
      val plain = encodePage()
      if withDictionary.bytes.length + added < plain.bytes.length then
        useDict = true
        trialPage = dictionary
        trialEntries = entries
        trialBytes = dictBytes.size
        trialRaw = dictRaw
        addDataPage(withDictionary)
      else
        // Without the entries that only this page would have used
        dictPage = trialPage
        forgetDictionary()
        addDataPage(plain)

  /** The dictionary page with every entry so far */
  private def finalDictionary: ColumnWriter.EncodedPage =
    if trialPage != null && trialEntries == dictionarySize then
      trialPage
    else
      encodeDictionary()

  private def encodePage(): ColumnWriter.EncodedPage =
    val body = ByteBuf(1024)
    if maxRep > 0 then
      writeLevels(repLevels, maxRep, body)
    if maxDef > 0 then
      writeLevels(defLevels, maxDef, body)
    val encoding =
      if useDict && dictionarySize > 0 then
        val bw = math.max(1, BitPacking.bitWidthOf(dictionarySize - 1))
        body.writeByte(bw)
        RleEncoder.encode(dictIndices, bw, body)
        Encoding.RLE_DICTIONARY
      else
        if physical == PhysicalType.BOOLEAN then
          PlainEncoder.writeBooleans(boolValues, body)
        else
          body.write(plainValues)
        Encoding.PLAIN
    val compressed = Compressors.compress(codec, body.array, body.size, level)
    val header     = PageHeader(
      pageType = PageType.DATA_PAGE,
      uncompressedSize = body.size,
      compressedSize = compressed.length,
      crc = checksum(compressed),
      dataPage = Some(DataPageHeader(pageValues, encoding, Encoding.RLE, Encoding.RLE)),
      dataPageV2 = None,
      dictionaryPage = None
    )
    ColumnWriter.EncodedPage(encoding, header, compressed)

  end encodePage

  private def encodeDictionary(): ColumnWriter.EncodedPage =
    val compressed = Compressors.compress(codec, dictBytes.array, dictBytes.size, level)
    val header     = PageHeader(
      pageType = PageType.DICTIONARY_PAGE,
      uncompressedSize = dictBytes.size,
      compressedSize = compressed.length,
      crc = checksum(compressed),
      dataPage = None,
      dataPageV2 = None,
      dictionaryPage = Some(DictionaryPageHeader(dictionarySize, Encoding.PLAIN))
    )
    ColumnWriter.EncodedPage(Encoding.PLAIN, header, compressed)

  private def addDataPage(page: ColumnWriter.EncodedPage): Unit =
    if page.encoding == Encoding.PLAIN then
      usedPlainPage = true
    else
      usedDictPage = true
    pages += page.bytes
    pagesSize += page.bytes.length
    uncompressedSize += page.rawSize

  /** The CRC of a page: of its bytes as stored, which its header is not part of */
  private def checksum(body: Array[Byte]): Option[Int] =
    if options.writeChecksums then
      Some(CRC32.compute(body))
    else
      None

  private def writeLevels(levels: IntBuf, max: Int, body: ByteBuf): Unit =
    val lenPos = body.size
    body.writeIntLE(0)
    RleEncoder.encode(levels, BitPacking.bitWidthOf(max), body)
    body.setIntLE(lenPos, body.size - lenPos - 4)

  /** Writes the column chunk of the current row group and resets for the next one */
  // The compressed dictionary page with its header, set by finishPages
  private var dictPage: ColumnWriter.EncodedPage = null
  private var finished                           = false

  /**
    * Closes the last page and compresses the dictionary page, the CPU work of [[writeChunk]].
    * Column writers don't share state, so the writers of a row group can finish their pages in
    * parallel.
    */
  def finishPages(): Unit =
    if !finished then
      flushPage()
      if usedDictPage then
        if dictPage == null then
          dictPage = finalDictionary
        uncompressedSize += dictPage.rawSize
      finished = true

  def writeChunk(out: CountingOutput): ColumnChunkMeta =
    finishPages()
    val start = out.position
    // The dictionary page goes first, and its size counts toward the chunk's sizes
    val dictOffset =
      if dictPage != null then
        out.write(dictPage.bytes)
        Some(start)
      else
        None
    val dataOffset = out.position
    pages.foreach(out.write)
    val encodings = Seq.newBuilder[Encoding]
    if usedDictPage || usedPlainPage then
      encodings += Encoding.PLAIN
    if maxRep > 0 || maxDef > 0 then
      encodings += Encoding.RLE
    if usedDictPage then
      encodings += Encoding.RLE_DICTIONARY
    val meta = ColumnChunkMeta(
      path = field.path,
      physicalType = physical,
      encodings = encodings.result(),
      codec = codec,
      numValues = chunkValues,
      totalUncompressedSize = uncompressedSize,
      totalCompressedSize = out.position - start,
      dataPageOffset = dataOffset,
      dictionaryPageOffset = dictOffset,
      statistics = Some(stats.result()),
      offsetIndexOffset = None,
      offsetIndexLength = None,
      columnIndexOffset = None,
      columnIndexLength = None,
      bloomFilterOffset = None,
      bloomFilterLength = None,
      filePath = None,
      isEncrypted = false
    )
    reset()
    meta

  end writeChunk

  private def reset(): Unit =
    pages.clear()
    pagesSize = 0
    uncompressedSize = 0
    chunkValues = 0
    usedPlainPage = false
    usedDictPage = false
    useDict = canUseDict
    dictPage = null
    finished = false
    dictValues = 0
    dictRaw = 0
    dictChecked = false
    onTrial = false
    trialEntries = 0
    trialBytes = 0
    trialPage = null
    trialRaw = 0
    // The writer's dictionary is cleared below, so the indices of the reader's entries are stale
    remapFor = null
    if longDict != null then
      longDict.clear()
    else
      bytesDict.clear()
    dictBytes.reset()
    stats.reset()

end ColumnWriter

private[parquet] object ColumnWriter:
  /** The values of a row group after which the writer checks that its dictionary pays off */
  val DictCheckValues = 20000

  /** The number of values over which a dictionary on trial has to pay off: about a row group's */
  val DictTrialValues = 1 << 17

  /** A page as it is written: its header, then its compressed body */
  final class EncodedPage(val encoding: Encoding, header: PageHeader, body: Array[Byte]):
    private val headerBytes = MetadataEncoder.pageHeader(header)

    val bytes: Array[Byte] = java.util.Arrays.copyOf(headerBytes, headerBytes.length + body.length)

    System.arraycopy(body, 0, bytes, headerBytes.length, body.length)

    /** The page's size with the body uncompressed */
    val rawSize: Int = headerBytes.length + header.uncompressedSize

  /**
    * How many distinct values `total` values would have, when the first `values` of them had
    * `distinct` and all are drawn evenly from one set. An uneven set gives more
    */
  private[writer] def expectedDistinct(values: Int, distinct: Int, total: Int): Int =
    if distinct >= values then
      total
    else
      // A set of `size` values shows size * (1 - e^(-n / size)) of them in n draws. With
      // x = values / size, find the x where (1 - e^-x) / x, which falls from 1, is the share seen
      val share = distinct.toDouble / values
      var low   = 0.0
      var high  = 1 / share
      var i     = 0
      while i < 40 do
        val x = (low + high) / 2
        if -math.expm1(-x) / x > share then
          low = x
        else
          high = x
        i += 1
      val size = values / high
      math.min(total.toDouble, math.ceil(-size * math.expm1(-total / size))).toInt

end ColumnWriter

/** PLAIN encoding of booleans */
private[parquet] object PlainEncoder:
  /** Booleans are bit-packed, least-significant bit first */
  def writeBooleans(values: IntBuf, out: ByteBuf): Unit =
    var acc  = 0
    var bits = 0
    var i    = 0
    while i < values.size do
      acc |= (values(i) & 1) << bits
      bits += 1
      if bits == 8 then
        out.writeByte(acc)
        acc = 0
        bits = 0
      i += 1
    if bits > 0 then
      out.writeByte(acc)

end PlainEncoder
