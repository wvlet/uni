package wvlet.uni.cloud.parquet.column

import wvlet.uni.io.codec.Bytes
import wvlet.uni.io.codec.Snappy
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.ParquetReadOptions
import wvlet.uni.cloud.parquet.codec.Codecs
import wvlet.uni.cloud.parquet.encoding.BitPacking
import wvlet.uni.cloud.parquet.encoding.RleBitPackedDecoder
import wvlet.uni.cloud.parquet.encoding.ValueDecoder
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.cloud.parquet.io.ByteReader
import wvlet.uni.cloud.parquet.thrift.CompactProtocol

/**
  * Reads a column chunk for the selected rows of each batch only, the columns a row filter does not
  * need (late materialization).
  *
  * Each level entry of a flat column is a row, so a page header tells how many rows the page holds.
  * A page with no selected row is skipped without being decompressed. In the others, the values of
  * a batch's selected rows are gathered in one call per page: PLAIN pages read them in place (in
  * bulk when they are consecutive), dictionary pages expand indices up to the last selected value
  * and look up only the selected ones, and pages of other encodings are decoded once and the
  * selected values copied out. The dictionary page is decoded when a page first needs it.
  *
  * In a column with repetition levels (below a list or map) a row has any number of entries, and
  * may continue into the next page. Each zero repetition level starts a row, so a page's rows are
  * counted from those levels. They come first in the page, which needs no more than that prefix
  * decompressed (see [[countRows]]).
  *
  * [[select]] hands out values and levels of the selected rows only, as a [[ColumnData]]: entry k
  * of a flat column is the k-th selected row.
  */
private[parquet] final class SelectiveCursor(
    val field: ParquetField.Primitive,
    meta: ColumnChunkMeta,
    input: ChunkInput,
    int32AsLong: Boolean = false,
    dictionaryCodesOnly: Boolean = false,
    verifyChecksums: Boolean = false,
    maxDecodedBytes: Long = ParquetReadOptions.DefaultMaxDecodedBytes
):
  import SelectiveCursor.*

  private val maxDef = field.maxDefinitionLevel
  private val maxRep = field.maxRepetitionLevel
  if maxDef > Byte.MaxValue || maxRep > Byte.MaxValue then
    throw ParquetException.unsupported(
      s"column ${field.pathString} nested more than ${Byte.MaxValue} levels deep"
    )

  private val total: Long = meta.numValues
  if total < 0 then
    throw ParquetException.corrupt(s"column ${field.pathString} has ${total} values")

  // Position in the chunk, and the entries of the pages read or skipped so far
  private var pos        = 0L
  private var levelsRead = 0L

  // The dictionary page, kept compressed until a page needs its values
  private var dictPage: Array[Byte]           = null
  private var dictHeader: PageHeader          = null
  private var dictValues                      = 0
  private var dictionary: Option[ValueBuffer] = None
  // A dictionary page's expanded indices, from LevelBuffers.ints like positions
  private var pageIndices: Array[Int] = null

  // The page being read: its definition levels, whether every entry has a value, the entry of the
  // next row, and the entries left. ordinal counts the values before entry ordEntry.
  private var pageDefs: Array[Byte] = null
  private var allValid              = true
  private var entry                 = 0
  private var pageLeft              = 0
  private var ordEntry              = 0
  private var ordinal               = 0
  private var values: PageValues    = null
  // The value ordinals of the selected rows of one page, gathered in one call. Scratch arrays come
  // from LevelBuffers, as a new cursor reads each row group, and go back when the chunk ends.
  private var positions: Array[Int] = null

  /** `a` when it holds `n`, else a pooled array that does, `a` going back to the pool */
  private def borrowInts(a: Array[Int], n: Int): Array[Int] =
    if a != null && a.length >= n then
      a
    else
      if a != null then
        LevelBuffers.ints.release(a)
      LevelBuffers.ints.borrow(math.max(n, 64))

  // The buffer compressed pages decode into, from PageBuffers, and the offset of the last page in
  // the array pageBytes returned
  private var pageBuffer: Array[Byte] = null
  private var pageOffset              = 0

  // The row of the batch being read
  private var row = 0

  // With repetition levels: those of the page being read
  private var pageReps: Array[Byte] = null
  // The next data page, whose body starts at pos, once its header is read; and once countRows has
  // run, the rows that start in it (else -1), whether it continues a row, and its decompressed bytes
  // if all of them were needed
  private var ahead: PageHeader       = null
  private var aheadStarts             = -1
  private var aheadContinues          = false
  private var aheadBytes: Array[Byte] = null
  private var aheadOffset             = 0
  private var aheadVerified           = false
  // The rows of the batches before, and those seekRow passed
  private var rowsBefore = 0L
  private var rowsPassed = 0
  // The decompressed start of a page
  private var prefix: Array[Byte] = null

  private def newValues(capacity: Int): ValueBuffer =
    val b = ValueDecoder.newBuffer(field.physicalType, capacity, int32AsLong)
    if dictionaryCodesOnly then
      b match
        case x: BinaryBuffer =>
          x.codesOnly = true
        case _ =>
    b

  /**
    * Reads the next `rows` rows, and returns the values of those at the first `n` of `selected`
    * (row numbers within these rows, in increasing order). With `n` = 0 the rows are skipped.
    */
  def select(rows: Int, selected: Array[Int], n: Int): ColumnData =
    if maxRep > 0 then
      selectLists(rows, selected, n)
    else
      selectFlat(rows, selected, n)

  private def selectFlat(rows: Int, selected: Array[Int], n: Int): ColumnData =
    val out  = newValues(math.max(n, 1))
    var defs =
      if maxDef > 0 then
        LevelBuffers.bytes.borrow(math.max(n, 1))
      else
        null
    var anyNull = false
    var o       = 0
    var j       = 0
    row = 0
    while row < rows do
      if pageLeft == 0 then
        nextPage(rows, selected, j, n)
      if row < rows then
        // The page's entries [entry, entry + m) are the batch's rows [row, row + m)
        val m     = math.min(pageLeft, rows - row)
        val shift = entry - row
        val most  = math.min(m, n - j)
        if positions == null || positions.length < most then
          positions = borrowInts(positions, most)
        var c = 0
        while j < n && selected(j) < row + m do
          val e = selected(j) + shift
          if allValid then
            positions(c) = e
            c += 1
            if defs != null then
              defs(o) = maxDef.toByte
          else
            val d = pageDefs(e)
            defs(o) = d
            if d == maxDef then
              positions(c) = ordinalAt(e)
              c += 1
            else
              anyNull = true
          o += 1
          j += 1
        if c > 0 then
          values.gather(positions, c, out)
        pass(m)
        if pageLeft == 0 then
          values = null
      end if
    end while
    if j != n then
      throw IllegalArgumentException(s"${n - j} selected rows are beyond the batch's ${rows} rows")
    if defs != null && !anyNull then
      // Every selected row has a value: without levels, the vector takes the values as they are
      LevelBuffers.bytes.release(defs)
      defs = null
    ColumnData(field, out, defs, null, n)

  end selectFlat

  private def selectLists(rows: Int, selected: Array[Int], n: Int): ColumnData =
    val capacity = math.min(total, 1024L).toInt
    val out      = newValues(capacity)
    var reps     = LevelBuffers.bytes.borrow(capacity)
    var defs     = LevelBuffers.bytes.borrow(capacity)
    var anyNull  = false
    // Entries handed out, the last row started, whether it is selected, and the next selected one
    var o      = 0
    var cur    = -1
    var taking = false
    var j      = 0
    var done   = false

    def startsInRow(): Nothing =
      throw ParquetException.corrupt(s"column ${field.pathString} starts in the middle of a row")

    while !done do
      if pageLeft == 0 then
        if !findPage() then
          if cur < rows - 1 then
            throw ParquetException.corrupt(
              s"column ${field.pathString} ends after ${levelsRead} of ${total} values"
            )
          done = true
        else if j < n && cur < rows - 1 && likelyAhead(selected(j) - cur, cur) then
          loadAhead()
        else
          countRows()
          if aheadContinues && cur < 0 then
            startsInRow()
          val last = cur.toLong + aheadStarts
          if cur == rows - 1 && !aheadContinues then
            done = true
          else if last < rows && !(taking && aheadContinues) && (j >= n || selected(j) > last) then
            // No selected row in this page
            pos += ahead.compressedSize
            clearAhead()
            if last > cur then
              taking = false
            cur = last.toInt
          else
            loadAhead()
      else
        // The selected rows' values in this page are gathered in one call
        var c   = 0
        val end = entry + pageLeft
        if cur < 0 && pageReps(entry) != 0 then
          startsInRow()
        while entry < end && !done do
          if !taking || pageReps(entry) == 0 then
            // Pass the rows before the next selected one, or to the batch's end
            val next =
              if j < n then
                selected(j)
              else
                rows
            entry = seekRow(entry, end, next - cur)
            cur += rowsPassed
            taking = false
            if entry < end then
              if next == rows then
                done = true
              else
                cur = next
                j += 1
                taking = true
          if taking && entry < end then
            // Take the row, or what this page has left of it, with the selected rows right after it
            var run = 1
            while j + run - 1 < n && selected(j + run - 1) == cur + run do
              run += 1
            val e     = entry
            val until = seekRow(e + 1, end, run)
            val m     = until - e
            cur += rowsPassed
            j += rowsPassed
            if reps.length - o < m then
              reps = grown(reps, o, m)
            if defs.length - o < m then
              defs = grown(defs, o, m)
            System.arraycopy(pageReps, e, reps, o, m)
            System.arraycopy(pageDefs, e, defs, o, m)
            o += m
            if positions == null || positions.length - c < m then
              positions = grownInts(positions, c, m)
            var v =
              if allValid then
                e
              else
                ordinalAt(e)
            var i = e
            while i < until do
              if allValid || pageDefs(i) == maxDef then
                positions(c) = v
                c += 1
                v += 1
              else
                anyNull = true
              i += 1
            entry = until
          end if
        end while
        pageLeft = end - entry
        if c > 0 then
          values.gather(positions, c, out)
        if pageLeft == 0 then
          values = null
    end while
    if j != n then
      throw IllegalArgumentException(s"${n - j} selected rows are beyond the batch's ${rows} rows")
    if !anyNull then
      LevelBuffers.bytes.release(defs)
      defs = null
    rowsBefore += rows
    ColumnData(field, out, defs, reps, o)

  end selectLists

  /**
    * Whether the `k`-th row to start after row `cur` probably starts in the first half of the page
    * `ahead`, judging by the pages before it. Then counting the page's rows first is wasted work.
    */
  private def likelyAhead(k: Int, cur: Int): Boolean =
    k == 1 || {
      val entries = pageValues(ahead)
      val before  = levelsRead - entries
      before > 0 && k.toDouble * before * 2 <= (rowsBefore + cur + 1).toDouble * entries
    }

  /**
    * The entry in [from, end) where the `k`-th row to start there starts, or `end`. Sets
    * [[rowsPassed]] to the rows that start before it.
    */
  private def seekRow(from: Int, end: Int, k: Int): Int =
    var i      = from
    var passed = 0
    // Eight entries at a time, while the row isn't among them
    var more = true
    while more && i + 8 <= end do
      val starts = 8 - nonZeroLevels(Bytes.wordLE(pageReps, i))
      if passed + starts < k then
        passed += starts
        i += 8
      else
        more = false
    more = true
    while more && i < end do
      if pageReps(i) == 0 then
        if passed + 1 == k then
          more = false
        else
          passed += 1
          i += 1
      else
        i += 1
    rowsPassed = passed
    i

  /** `a` with room for `m` more entries after its first `n`; `a` goes back to the pool */
  private def grown(a: Array[Byte], n: Int, m: Int): Array[Byte] =
    val b = LevelBuffers.bytes.borrow(ValueBuffer.grow(a.length, n + m))
    System.arraycopy(a, 0, b, 0, n)
    LevelBuffers.bytes.release(a)
    b

  private def grownInts(a: Array[Int], n: Int, m: Int): Array[Int] =
    if a == null then
      LevelBuffers.ints.borrow(math.max(n + m, 64))
    else
      val b = LevelBuffers.ints.borrow(ValueBuffer.grow(a.length, n + m))
      System.arraycopy(a, 0, b, 0, n)
      LevelBuffers.ints.release(a)
      b

  /**
    * Reads headers until that of a data page with entries is in `ahead`; false at the chunk's end
    */
  private def findPage(): Boolean =
    while ahead == null && pos < input.length && levelsRead < total do
      val header = readHeader()
      if isDataPage(header) then
        ahead = header
    ahead != null

  private def clearAhead(): Unit =
    ahead = null
    aheadStarts = -1
    aheadBytes = null
    aheadVerified = false

  private def loadAhead(): Unit =
    load(ahead, pageValues(ahead))
    clearAhead()

  /**
    * Counts the rows that start in the page `ahead`. Repetition levels are not compressed in a v2
    * page, and start the body of a v1 page. An uncompressed or Snappy page is read only that far;
    * other codecs decompress it whole, which [[load]] then doesn't repeat.
    */
  private def countRows(): Unit =
    if aheadStarts < 0 then
      val size  = ahead.compressedSize
      val k     = pageValues(ahead)
      val width = BitPacking.bitWidthOf(maxRep)
      if verifyChecksums then
        val chunk = input.bytes(pos, size)
        PageChecksum.verify(field, ahead, chunk, input.offset)
        aheadVerified = true
      val decoder =
        ahead.pageType match
          case PageType.DATA_PAGE =>
            val raw = ahead.uncompressedSize
            Codecs.checkUncompressedSize(meta.codec, size, raw)
            checkPageSize(raw)
            if ahead.dataPage.get.repetitionLevelEncoding != Encoding.RLE then
              null
            else
              def levelsAt(buf: Array[Byte], start: Int): RleBitPackedDecoder =
                val len = Bytes.intLE(buf, start)
                RleBitPackedDecoder(buf, start + 4, start + 4 + len, width)
              if raw < 4 then
                throw ParquetException.corrupt("a data page ends before its repetition levels")
              meta.codec match
                case CompressionCodec.UNCOMPRESSED =>
                  if raw != size then
                    throw ParquetException.corrupt(
                      s"uncompressed page has ${size} bytes, but its header says ${raw}"
                    )
                  val len = levelsLength(input.bytes(pos, 4), input.offset, raw)
                  levelsAt(input.bytes(pos, 4 + len), input.offset)
                case CompressionCodec.SNAPPY =>
                  readPrefix(4)
                  readPrefix(4 + levelsLength(prefix, 0, raw))
                  levelsAt(prefix, 0)
                case _ =>
                  aheadBytes = pageBytes(input.bytes(pos, size), input.offset, size, raw)
                  aheadOffset = pageOffset
                  levelsLength(aheadBytes, aheadOffset, raw)
                  levelsAt(aheadBytes, aheadOffset)
          case _ =>
            val len = ahead.dataPageV2.get.repetitionLevelsByteLength
            if len < 0 || len > size then
              throw ParquetException.corrupt("data page v2 level lengths are out of range")
            val buf = input.bytes(pos, len)
            RleBitPackedDecoder(buf, input.offset, input.offset + len, width)
      if decoder == null then
        // The deprecated BIT_PACKED levels
        checkBudget(ahead, k)
        val chunk = input.bytes(pos, size)
        val page  = pageBytes(chunk, input.offset, size, ahead.uncompressedSize)
        val r     = ByteReader(page, pageOffset, pageOffset + ahead.uncompressedSize)
        ensurePageLevels(k)
        ColumnChunkCursor.readLevelsV1(
          r,
          ahead.dataPage.get.repetitionLevelEncoding,
          maxRep,
          pageReps,
          0,
          k
        )
        aheadContinues = pageReps(0) != 0
        aheadStarts = (0 until k).count(pageReps(_) == 0)
      else
        val first = decoder.countZeros(1)
        aheadContinues = first == 0
        aheadStarts = first + decoder.countZeros(k - 1)
    end if

  end countRows

  /** The length of a v1 page's repetition levels, stored before them at `at`, checked */
  private def levelsLength(buf: Array[Byte], at: Int, pageSize: Int): Int =
    val len = Bytes.intLE(buf, at)
    if len < 0 || len > pageSize - 4 then
      throw ParquetException.corrupt(s"${len} bytes of repetition levels overrun their page")
    len

  /** Decompresses the first `want` bytes of the Snappy page `ahead` into `prefix` */
  private def readPrefix(want: Int): Unit =
    if prefix == null || prefix.length < want then
      PageBuffers.release(prefix)
      prefix = PageBuffers.borrow(math.max(want, 4096))
    val size = ahead.compressedSize
    var n    = math.min(size, PrefixRead)
    while
      val chunk = input.bytes(pos, n)
      val got   = ParquetException.fromCodec(
        Snappy.decodePrefix(chunk, input.offset, n, prefix, ahead.uncompressedSize, want)
      )
      if got < want && n == size then
        throw ParquetException.corrupt(s"a page of column ${field.pathString} ends early")
      got < want
    do
      n = math.min(size.toLong, n * 4L).toInt

  private def ensurePageLevels(k: Int): Unit =
    if pageDefs == null || pageDefs.length < k then
      if pageDefs != null then
        LevelBuffers.bytes.release(pageDefs)
      pageDefs = LevelBuffers.bytes.borrow(k)
    if maxRep > 0 && (pageReps == null || pageReps.length < k) then
      if pageReps != null then
        LevelBuffers.bytes.release(pageReps)
      pageReps = LevelBuffers.bytes.borrow(k)

  /** Moves past `k` entries of the page */
  private def pass(k: Int): Unit =
    entry += k
    pageLeft -= k
    row += k

  /** The number of values before entry `e` of the page, for entries in increasing order */
  private def ordinalAt(e: Int): Int =
    var c = ordinal
    var i = ordEntry
    if maxDef == 1 then
      // Levels of a flat optional column are bytes 0 or 1: count eight at a time, as bits set.
      // Selected rows can be far apart, so this pass covers most of the page's entries.
      while i + 8 <= e do
        c += java.lang.Long.bitCount(Bytes.wordLE(pageDefs, i))
        i += 8
    else
      val max = maxDef * 0x0101010101010101L
      while i + 8 <= e do
        c += 8 - nonZeroLevels(Bytes.wordLE(pageDefs, i) ^ max)
        i += 8
    while i < e do
      if pageDefs(i) == maxDef then
        c += 1
      i += 1
    ordinal = c
    ordEntry = e
    c

  /** Fails when the chunk has values beyond the row group's rows; frees the page buffer */
  def checkDone(): Unit =
    if pageLeft > 0 || ahead != null then
      throw ParquetException.corrupt(
        s"column ${field.pathString} has more values than the row group has rows"
      )
    while pos < input.length && levelsRead < total do
      val header = readHeader()
      if header.pageType == PageType.DATA_PAGE || header.pageType == PageType.DATA_PAGE_V2 then
        if pageValues(header) > 0 then
          throw ParquetException.corrupt(
            s"column ${field.pathString} has more values than the row group has rows"
          )
      pos += header.compressedSize
    release()

  private def release(): Unit =
    if positions != null then
      LevelBuffers.ints.release(positions)
      positions = null
    if pageIndices != null then
      LevelBuffers.ints.release(pageIndices)
      pageIndices = null
    if pageBuffer != null then
      PageBuffers.release(pageBuffer)
      pageBuffer = null
    if pageDefs != null then
      LevelBuffers.bytes.release(pageDefs)
      pageDefs = null
    if pageReps != null then
      LevelBuffers.bytes.release(pageReps)
      pageReps = null
    if prefix != null then
      PageBuffers.release(prefix)
      prefix = null

  private def pageValues(h: PageHeader): Int =
    h.pageType match
      case PageType.DATA_PAGE =>
        h.dataPage
          .getOrElse(throw ParquetException.corrupt("data page without its header"))
          .numValues
      case _ =>
        h.dataPageV2
          .getOrElse(throw ParquetException.corrupt("data page v2 without its header"))
          .numValues

  /**
    * Reads page headers until a data page with a selected row, or one that ends past the batch, is
    * loaded. Pages that end in the batch and hold no selected row are skipped, as their rows are.
    * `j` is the next selected row's index in `selected`.
    */
  private def nextPage(rows: Int, selected: Array[Int], j: Int, n: Int): Unit =
    while pageLeft == 0 && row < rows do
      if pos >= input.length || levelsRead >= total then
        throw ParquetException.corrupt(
          s"column ${field.pathString} ends after ${levelsRead} of ${total} values"
        )
      val header = readHeader()
      if isDataPage(header) then
        val k = pageValues(header)
        if row + k <= rows && (j >= n || selected(j) >= row + k) then
          // No selected row in this page
          pos += header.compressedSize
          row += k
        else
          load(header, k)

  /**
    * Whether the page whose header was just read is a data page with entries, which are then
    * counted as read. Others are passed, keeping a dictionary.
    */
  private def isDataPage(header: PageHeader): Boolean =
    val size = header.compressedSize
    if size < 0 then
      throw ParquetException.corrupt(s"negative page size ${size}")
    if size > input.length - pos then
      throw ParquetException.corrupt(
        s"a page of column ${field.pathString} needs ${size} bytes, but only ${input.length -
            pos} remain"
      )
    header.pageType match
      case PageType.DICTIONARY_PAGE =>
        val d = header
          .dictionaryPage
          .getOrElse(throw ParquetException.corrupt("dictionary page without its header"))
        if d.numValues < 0 then
          throw ParquetException.corrupt(s"dictionary has ${d.numValues} values")
        keepDictionary(header, d.numValues)
        false
      case PageType.DATA_PAGE | PageType.DATA_PAGE_V2 =>
        val k = pageValues(header)
        if k < 0 || k > total - levelsRead then
          throw ParquetException.corrupt(
            s"a page of column ${field
                .pathString} has ${k} values, more than the chunk's remaining ${total - levelsRead}"
          )
        levelsRead += k
        if k == 0 then
          pos += size
        k > 0
      case _ =>
        // Index pages are not used by readers
        pos += size
        false

  end isDataPage

  /** Keeps the dictionary page at `pos` compressed, until a page needs its values */
  private def keepDictionary(header: PageHeader, numValues: Int): Unit =
    val size  = header.compressedSize
    val chunk = input.bytes(pos, size)
    val start = input.offset
    dictPage = java.util.Arrays.copyOfRange(chunk, start, start + size)
    dictHeader = header
    dictValues = numValues
    dictionary = None
    pos += size

  /**
    * An upper bound of the bytes that `rows` of the chunk's rows take once decoded, like the one
    * [[ColumnChunkCursor]] checks page by page against its limits. Binary values from a dictionary
    * are bounded by its longest entry, so this decodes the dictionary page, which comes first.
    * DELTA_BYTE_ARRAY values share prefixes, so theirs is unbounded.
    *
    * A row below a list may hold any number of the chunk's entries, so there the bound is that of
    * the whole chunk, and includes the levels and what Assembly allocates per entry.
    */
  def decodedBound(rows: Long): Long =
    if maxRep == 0 then
      valuesBound(rows)
    else
      sumOfProduct(valuesBound(total), listEntryBytes(field), total)

  /** The bound for `rows` entries, which are rows in a flat column */
  private def valuesBound(rows: Long): Long =
    val width = ValueDecoder.fixedWidth(field.physicalType, field.typeLength)
    field.physicalType match
      case PhysicalType.BYTE_ARRAY | PhysicalType.FIXED_LEN_BYTE_ARRAY | PhysicalType.INT96 =>
        if meta.encodings.contains(Encoding.DELTA_BYTE_ARRAY) then
          Long.MaxValue
        else
          // PLAIN values take no more than their pages, plus an offset each
          val plain = sumOfProduct(meta.totalUncompressedSize, 4, total)
          if meta
              .encodings
              .exists(e => e == Encoding.PLAIN_DICTIONARY || e == Encoding.RLE_DICTIONARY)
          then
            if pos == 0 && dictPage == null && dictionary.isEmpty && input.length > 0 then
              val header = readHeader()
              header.dictionaryPage match
                case Some(d) if header.pageType == PageType.DICTIONARY_PAGE =>
                  if d.numValues < 0 then
                    throw ParquetException.corrupt(s"dictionary has ${d.numValues} values")
                  if header.compressedSize < 0 || header.compressedSize > input.length - pos then
                    throw ParquetException.corrupt(
                      s"a page of column ${field.pathString} overruns its chunk"
                    )
                  keepDictionary(header, d.numValues)
                case _ =>
                  pos = 0
            if dictPage == null && dictionary.isEmpty then
              plain
            else
              dictionaryValues() match
                case d: BinaryBuffer =>
                  sumOfProduct(plain, d.maxLength, rows)
                case _ =>
                  plain
          else
            plain
      case _ =>
        // Fixed-size values, or bits for booleans
        sumOfProduct(0L, math.max(width, 1), rows)
    end match

  end valuesBound

  /**
    * Fails when a page of `k` entries would need more than maxDecodedBytes for its levels and
    * values, before any array is sized by `k`
    */
  private def checkBudget(header: PageHeader, k: Int): Unit =
    val encoding =
      header.pageType match
        case PageType.DATA_PAGE =>
          header.dataPage.get.encoding
        case _ =>
          header.dataPageV2.get.encoding
    val tpe      = field.physicalType
    val perValue =
      encoding match
        // Read in place
        case Encoding.PLAIN =>
          0
        // Expanded indices
        case Encoding.PLAIN_DICTIONARY | Encoding.RLE_DICTIONARY =>
          4
        // Decoded into a buffer of their own
        case _ =>
          ValueDecoder.slotWidth(tpe, int32AsLong) +
            ValueDecoder.scratchBytesPerValue(encoding, tpe, field.typeLength)
    val perEntry =
      perValue + (
        if maxDef > 0 then
          1
        else
          0
      ) + (
        // A repetition level, and the position of a selected value
        if maxRep > 0 then
          5
        else
          0
      )
    val bytes = k.toLong * perEntry
    if bytes > maxDecodedBytes then
      throw ParquetException.overBudget(field.pathString, bytes, maxDecodedBytes)

  end checkBudget

  /**
    * Fails when a page would decompress to more than maxDecodedBytes: a codec may legally expand a
    * page thousands of times
    */
  private def checkPageSize(uncompressedSize: Int): Unit =
    if meta.codec != CompressionCodec.UNCOMPRESSED && uncompressedSize > maxDecodedBytes then
      throw ParquetException.overBudget(field.pathString, uncompressedSize, maxDecodedBytes)

  /** Decodes the levels of a data page of `k` entries, and prepares its values */
  private def load(header: PageHeader, k: Int): Unit =
    checkBudget(header, k)
    val size      = header.compressedSize
    val chunk     = input.bytes(pos, size)
    val pageStart = input.offset
    pos += size
    if verifyChecksums && !aheadVerified then
      PageChecksum.verify(field, header, chunk, pageStart)
    if maxDef > 0 then
      ensurePageLevels(k)
    val levels =
      if maxDef > 0 then
        pageDefs
      else
        null
    var nonNull = k
    header.pageType match
      case PageType.DATA_PAGE =>
        val h    = header.dataPage.get
        val page =
          if aheadBytes != null then
            pageOffset = aheadOffset
            aheadBytes
          else
            pageBytes(chunk, pageStart, size, header.uncompressedSize)
        val pageEnd = pageOffset + header.uncompressedSize
        val pr      = ByteReader(page, pageOffset, pageEnd)
        if maxRep > 0 then
          ColumnChunkCursor.readLevelsV1(pr, h.repetitionLevelEncoding, maxRep, pageReps, 0, k)
        if maxDef > 0 then
          nonNull = ColumnChunkCursor.readLevelsV1(
            pr,
            h.definitionLevelEncoding,
            maxDef,
            levels,
            0,
            k
          )
        values = pageValuesOf(h.encoding, page, pr.pos, pageEnd, nonNull)
      case _ =>
        val h      = header.dataPageV2.get
        val repLen = h.repetitionLevelsByteLength
        val defLen = h.definitionLevelsByteLength
        if repLen < 0 || defLen < 0 || repLen.toLong + defLen > size then
          throw ParquetException.corrupt("data page v2 level lengths are out of range")
        // Some writers store repetition levels for a flat column too: they are all 0
        val defStart = pageStart + repLen
        if maxRep > 0 then
          RleBitPackedDecoder(chunk, pageStart, defStart, BitPacking.bitWidthOf(maxRep)).readLevels(
            pageReps,
            0,
            k,
            maxRep
          )
        if maxDef > 0 then
          nonNull = RleBitPackedDecoder(
            chunk,
            defStart,
            defStart + defLen,
            BitPacking.bitWidthOf(maxDef)
          ).readLevels(levels, 0, k, maxDef)
        val valuesStart = defStart + defLen
        val valuesLen   = size - repLen - defLen
        val rawLen      = header.uncompressedSize - repLen - defLen
        if rawLen == 0 then
          values = pageValuesOf(h.encoding, Array.emptyByteArray, 0, 0, nonNull)
        else if h.isCompressed && meta.codec != CompressionCodec.UNCOMPRESSED then
          val out = pageBytes(chunk, valuesStart, valuesLen, rawLen)
          values = pageValuesOf(h.encoding, out, pageOffset, pageOffset + rawLen, nonNull)
        else
          values = pageValuesOf(h.encoding, chunk, valuesStart, valuesStart + valuesLen, nonNull)
    end match
    entry = 0
    pageLeft = k
    allValid = nonNull == k
    ordEntry = 0
    ordinal = 0

  end load

  /** The dictionary, if [[decodedBound]] or a page needed its values */
  def decodedDictionary: Option[ValueBuffer] = dictionary

  private def dictionaryValues(): ValueBuffer =
    dictionary match
      case Some(d) =>
        d
      case None =>
        if dictPage == null then
          throw ParquetException.corrupt("dictionary-encoded page without a dictionary page")
        if verifyChecksums then
          PageChecksum.verify(field, dictHeader, dictPage, 0)
        val dictSize = dictHeader.uncompressedSize
        checkPageSize(dictSize)
        // Decoded into an array of its own: the page buffer holds the data page
        val page =
          if meta.codec == CompressionCodec.UNCOMPRESSED then
            if dictPage.length != dictSize then
              throw ParquetException.corrupt(
                s"uncompressed page has ${dictPage.length} bytes, but its header says ${dictSize}"
              )
            dictPage
          else
            Codecs.decompress(meta.codec, dictPage, 0, dictPage.length, dictSize)
        val d = newValues(math.min(dictValues, 1 << 16))
        ValueDecoder.decodePlain(
          field.physicalType,
          field.typeLength,
          page,
          0,
          dictSize,
          dictValues,
          d
        )
        dictionary = Some(d)
        dictPage = null
        dictHeader = null
        d

  /** The values of a page, `n` of them non-null, in [start, end) of `buf` */
  private def pageValuesOf(
      encoding: Encoding,
      buf: Array[Byte],
      start: Int,
      end: Int,
      n: Int
  ): PageValues =
    val tpe   = field.physicalType
    val least = ValueDecoder.minBytes(encoding, tpe, field.typeLength, n)
    if least > end - start then
      throw ParquetException.corrupt(
        s"a page of column ${field.pathString} has ${n} ${encoding} values in ${end -
          start} bytes, which need ${least}"
      )
    encoding match
      case _ if n == 0 =>
        NoValues
      case Encoding.PLAIN if tpe == PhysicalType.BOOLEAN =>
        PlainBooleans(buf, start, end)
      case Encoding.PLAIN if tpe == PhysicalType.BYTE_ARRAY =>
        PlainBinary(buf, start, end)
      case Encoding.PLAIN =>
        PlainFixed(field, buf, start, end)
      case Encoding.PLAIN_DICTIONARY | Encoding.RLE_DICTIONARY =>
        val dict = dictionaryValues()
        if start >= end then
          throw ParquetException.corrupt("dictionary index data is empty")
        if pageIndices == null || pageIndices.length < n then
          pageIndices = borrowInts(pageIndices, n)
        DictionaryValues(RleBitPackedDecoder(buf, start + 1, end, buf(start) & 0xff), dict, n)
      case _ =>
        val decoded = newValues(n)
        ValueDecoder.decode(
          encoding,
          tpe,
          field.typeLength,
          buf,
          start,
          end,
          n,
          decoded,
          dictionary,
          maxDataBytes = maxDecodedBytes
        )
        if decoded.size != n then
          throw ParquetException.corrupt(
            s"a page of column ${field.pathString} has ${decoded
                .size} values for ${n} non-null rows"
          )
        DecodedValues(decoded)
    end match

  end pageValuesOf

  private def readHeader(): PageHeader =
    // Headers hold statistics, which can be long, but not this long
    val limit              = math.min(input.length - pos, 64L * 1024 * 1024).toInt
    var n                  = math.min(limit, input.headerBytes)
    var header: PageHeader = null
    while header == null do
      val buf = input.bytes(pos, n)
      val off = input.offset
      val r   = ByteReader(buf, off, off + n)
      try
        header = MetadataDecoder.pageHeader(CompactProtocol.readStruct(r))
        pos += r.pos - off
      catch
        case e: ParquetException if n < limit =>
          n = math.min(limit.toLong, n.toLong * 4).toInt
    header

  /** The decompressed bytes of a page, at [pageOffset, pageOffset + uncompressedSize) */
  private def pageBytes(
      chunk: Array[Byte],
      start: Int,
      length: Int,
      uncompressedSize: Int
  ): Array[Byte] =
    // Before any buffer is sized by the header
    Codecs.checkUncompressedSize(meta.codec, length, uncompressedSize)
    checkPageSize(uncompressedSize)
    if meta.codec == CompressionCodec.UNCOMPRESSED then
      if length != uncompressedSize then
        throw ParquetException.corrupt(
          s"uncompressed page has ${length} bytes, but its header says ${uncompressedSize}"
        )
      pageOffset = start
      chunk
    else if Codecs.decodesInto(meta.codec) then
      if pageBuffer == null || pageBuffer.length < uncompressedSize then
        PageBuffers.release(pageBuffer)
        pageBuffer = PageBuffers.borrow(uncompressedSize)
      Codecs.decompressInto(meta.codec, chunk, start, length, pageBuffer, uncompressedSize)
      pageOffset = 0
      pageBuffer
    else
      pageOffset = 0
      Codecs.decompress(meta.codec, chunk, start, length, uncompressedSize)

  /** Dictionary indices, expanded up to the last value gathered so far */
  private final class DictionaryValues(decoder: RleBitPackedDecoder, dict: ValueBuffer, n: Int)
      extends PageValues:
    private var expanded = 0

    def gather(pos: Array[Int], c: Int, out: ValueBuffer): Unit =
      val last = pos(c - 1)
      if last >= n then
        outOfData()
      // The ordinals become dictionary indices in place: the caller is done with them
      if (last + 1 - expanded).toLong > SparseRatio.toLong * c then
        // Few values selected: read only theirs, skipping the indices between them
        var i = 0
        while i < c do
          pos(i) -= expanded
          i += 1
        decoder.readAt(pos, c)
      else
        decoder.read(pageIndices, expanded, last + 1 - expanded)
        var i = 0
        while i < c do
          pos(i) = pageIndices(pos(i))
          i += 1
      expanded = last + 1
      out.appendFromDictionary(dict, pos, c)

end SelectiveCursor

private[parquet] object SelectiveCursor:

  // The least of a compressed page to read for its repetition levels
  private final val PrefixRead = 1024

  /**
    * Bytes that an entry of a column below a list takes besides its value: its levels, and what
    * Assembly allocates (see ColumnChunkCursor.assemblyWidth)
    */
  def listEntryBytes(field: ParquetField.Primitive): Int =
    2 +
      ColumnChunkCursor.listAssemblyWidth(
        ValueDecoder.slotWidth(field.physicalType),
        field.maxRepetitionLevel
      )

  /** base + a * b for a >= 0, or Long.MaxValue when that overflows: counts come from the file */
  private def sumOfProduct(base: Long, a: Int, b: Long): Long =
    if base < 0 || b < 0 || base.toDouble + a.toDouble * b >= Long.MaxValue.toDouble then
      Long.MaxValue
    else
      base + a * b

  /** How many of the eight levels in `w` aren't 0. Levels are at most 127, so no byte carries. */
  private inline def nonZeroLevels(w: Long): Int = java
    .lang
    .Long
    .bitCount((w + 0x7f7f7f7f7f7f7f7fL) & 0x8080808080808080L)

  /**
    * The non-null values of a page. [[gather]] appends the values at the given ordinals, which
    * increase within a page, also across calls.
    */
  private[column] abstract class PageValues:
    def gather(pos: Array[Int], c: Int, out: ValueBuffer): Unit

  private object NoValues extends PageValues:
    def gather(pos: Array[Int], c: Int, out: ValueBuffer): Unit = outOfData()

  private def outOfData(): Nothing =
    throw ParquetException.corrupt("a page has fewer values than its definition levels require")

  /**
    * A dictionary page reads only the selected indices when it would otherwise expand more than
    * this many indices per selected value
    */
  private final val SparseRatio = 8

  /** Consecutive values from this many on are copied in bulk */
  private final val BulkRun = 16

  /** PLAIN values of a fixed size, read in place */
  private final class PlainFixed(
      field: ParquetField.Primitive,
      buf: Array[Byte],
      start: Int,
      end: Int
  ) extends PageValues:
    private val tpe   = field.physicalType
    private val width = ValueDecoder.fixedWidth(tpe, field.typeLength)

    def gather(pos: Array[Int], c: Int, out: ValueBuffer): Unit =
      if start.toLong + (pos(c - 1).toLong + 1) * width > end then
        outOfData()
      // Runs of consecutive values copy in bulk; a bulk call costs more than a few scalar reads
      var i = 0
      while i < c do
        var j = i + 1
        while j < c && pos(j) == pos(j - 1) + 1 do
          j += 1
        if j - i >= BulkRun then
          ValueDecoder.decodePlain(
            tpe,
            field.typeLength,
            buf,
            start + pos(i) * width,
            end,
            j - i,
            out
          )
        else
          scalar(pos, i, j, out)
        i = j

    /** Appends the values at pos(from until until), one at a time */
    private def scalar(pos: Array[Int], from: Int, until: Int, out: ValueBuffer): Unit =
      val c                                                 = until - from
      inline def each(inline set: (Int, Int) => Unit): Unit =
        var i = 0
        while i < c do
          set(i, start + pos(from + i) * width)
          i += 1
      out match
        case b: LongBuffer if tpe == PhysicalType.INT32 =>
          b.ensure(c)
          val v = b.values
          val s = b.size
          each((i, p) => v(s + i) = Bytes.intLE(buf, p).toLong)
          b.size += c
        case b: LongBuffer =>
          b.ensure(c)
          val v = b.values
          val s = b.size
          each((i, p) => v(s + i) = Bytes.wordLE(buf, p))
          b.size += c
        case b: IntBuffer =>
          b.ensure(c)
          val v = b.values
          val s = b.size
          each((i, p) => v(s + i) = Bytes.intLE(buf, p))
          b.size += c
        case b: FloatBuffer =>
          b.ensure(c)
          val v = b.values
          val s = b.size
          each((i, p) => v(s + i) = java.lang.Float.intBitsToFloat(Bytes.intLE(buf, p)))
          b.size += c
        case b: DoubleBuffer =>
          b.ensure(c)
          val v = b.values
          val s = b.size
          each((i, p) => v(s + i) = java.lang.Double.longBitsToDouble(Bytes.wordLE(buf, p)))
          b.size += c
        case b: BinaryBuffer =>
          b.ensureValues(c)
          b.ensureData(c * width)
          each((_, p) => b.add(buf, p, width))
        case other =>
          throw IllegalStateException(s"${tpe} values in ${other.getClass.getSimpleName}")
      end match

    end scalar

  end PlainFixed

  /** PLAIN booleans, one bit each */
  private final class PlainBooleans(buf: Array[Byte], start: Int, end: Int) extends PageValues:
    def gather(pos: Array[Int], c: Int, out: ValueBuffer): Unit =
      if start + (pos(c - 1).toLong >>> 3) >= end then
        outOfData()
      val b = out.asInstanceOf[BooleanBuffer]
      b.ensure(c)
      var i = 0
      while i < c do
        val k = pos(i)
        b.values(b.size + i) = ((buf(start + (k >>> 3)) >>> (k & 7)) & 1) != 0
        i += 1
      b.size += c

  /** PLAIN byte arrays, each after its 4-byte length, scanned in order */
  private final class PlainBinary(buf: Array[Byte], start: Int, end: Int) extends PageValues:
    // The position of the value with ordinal `next`
    private var p    = start
    private var next = 0

    private def lengthAt(): Int =
      if p + 4 > end then
        outOfData()
      val len = Bytes.intLE(buf, p)
      if len < 0 || len > end - p - 4 then
        throw ParquetException.corrupt(s"a byte array of ${len} bytes overruns its page")
      len

    def gather(pos: Array[Int], c: Int, out: ValueBuffer): Unit =
      val b = out.asInstanceOf[BinaryBuffer]
      b.ensureValues(c)
      var i = 0
      while i < c do
        val target = pos(i)
        while next < target do
          p += 4 + lengthAt()
          next += 1
        val len = lengthAt()
        b.add(buf, p + 4, len)
        p += 4 + len
        next += 1
        i += 1

  /** Values decoded beforehand, for encodings that can't be read in place */
  private final class DecodedValues(decoded: ValueBuffer) extends PageValues:
    def gather(pos: Array[Int], c: Int, out: ValueBuffer): Unit =
      if pos(c - 1) >= decoded.size then
        outOfData()
      decoded match
        case d: BinaryBuffer =>
          // Copied as plain values: a page of these has no dictionary entries
          val b = out.asInstanceOf[BinaryBuffer]
          b.ensureValues(c)
          var i = 0
          while i < c do
            b.add(d.data, d.offsets(pos(i)), d.length(pos(i)))
            i += 1
        case _ =>
          out.appendFromDictionary(decoded, pos, c)

end SelectiveCursor
