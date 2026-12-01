package wvlet.uni.io.codec

/**
  * FSE tables for the sequences section, packed so one lookup per state gives everything a sequence
  * needs, as zstd's `ZSTD_seqSymbol` does. An entry holds:
  *
  *   - bits 0-15: the next state's base (`FseTable.newState`)
  *   - bits 16-23: the number of state bits to read (`FseTable.nbBits`)
  *   - bits 24-31: the number of extra value bits to read
  *   - bits 32-63: the value's base, as an unsigned 32-bit number
  */
private[codec] object SeqTables:

  inline def nextState(e: Long): Int = (e & 0xffff).toInt
  inline def stateBits(e: Long): Int = ((e >>> 16) & 0xff).toInt
  inline def extraBits(e: Long): Int = ((e >>> 24) & 0xff).toInt
  inline def base(e: Long): Long     = e >>> 32

  def literalLengths(t: FseTable): Array[Long] = packed(t, Zstd.LLBase, Zstd.LLBits)

  def matchLengths(t: FseTable): Array[Long] = packed(t, Zstd.MLBase, Zstd.MLBits)

  /** Offset code c reads c extra bits on top of a base of 2^c */
  def offsets(t: FseTable): Array[Long] = packed(t, OffsetBase, OffsetBits)

  private val OffsetBits: Array[Int] = Array.tabulate(32)(c => c)
  private val OffsetBase: Array[Int] = Array.tabulate(32)(c => 1 << c)

  /** Packs `t`, reusing the entries packed for it by an earlier block (repeat mode) */
  private def packed(t: FseTable, bases: Array[Int], bits: Array[Int]): Array[Long] =
    if t.seqEntries == null then
      val size    = t.symbols.length
      val entries = new Array[Long](size)
      var i       = 0
      while i < size do
        val sym = t.symbols(i)
        if sym >= bases.length then
          Zstd.fail(s"sequence code ${sym} is out of range")
        entries(i) =
          (t.newState(i) & 0xffffL) |
            ((t.nbBits(i) & 0xffL) << 16) |
            ((bits(sym) & 0xffL) << 24) |
            ((bases(sym) & 0xffffffffL) << 32)
        i += 1
      t.seqEntries = entries
    t.seqEntries

end SeqTables

/** Decodes and executes the sequences of one block (RFC 8878 section 3.1.1.3.2) */
private[codec] object ZstdSequences:

  /**
    * Decodes `nbSeq` sequences from `src[start, end)`, copying literals from `literals` and matches
    * within `out` from `outputPos` to at most `outEnd`, and updates the repeat offsets in `rep`.
    *
    * The bit reader's state is one number here, the count of unread bits, and the inner loop reads
    * a whole sequence from one 8-byte load. What it can't cover goes through [[SequenceReader]],
    * one sequence at a time: the last sequence, the few at the start of the stream, and those of
    * more than 56 bits.
    *
    * The shape of this method matters to C2, which inlines [[resolveOffset]] and [[copySequence]]
    * either way: written out in the loop they cost 10-20% of the speed, as does a shared wide copy
    * in the rare path, or moving the inner loop to a method of its own. Measure every change here
    * on several JVM runs.
    *
    * @return
    *   the output position in the low 32 bits and the literals consumed in the high 32 bits
    */
  def decode(
      src: Array[Byte],
      start: Int,
      end: Int,
      nbSeq: Int,
      llTable: FseTable,
      mlTable: FseTable,
      ofTable: FseTable,
      literals: Array[Byte],
      regenSize: Int,
      out: Array[Byte],
      outputPos: Int,
      outEnd: Int,
      frameStart: Int,
      rep: Array[Int]
  ): Long =
    val llT     = SeqTables.literalLengths(llTable)
    val mlT     = SeqTables.matchLengths(mlTable)
    val ofT     = SeqTables.offsets(ofTable)
    val reader  = SequenceReader(src, start, end)
    var llState = reader.read(llTable.accuracyLog)
    var ofState = reader.read(ofTable.accuracyLog)
    var mlState = reader.read(mlTable.accuracyLog)
    var bitPos  = reader.bitPos
    var op      = outputPos
    var litPos  = 0
    var s       = 0

    inline def execute(offsetValue: Long, ml: Int, ll: Int, inline wide: Boolean): Unit =
      val offset = resolveOffset(offsetValue, ll, rep)
      if ll > regenSize - litPos || ll > outEnd - op then
        Zstd.fail("literal length is out of range")
      val matchPos = op + ll
      if offset <= 0 || offset > matchPos - frameStart then
        Zstd.fail(s"match offset ${offset} is out of range")
      if ml > outEnd - matchPos then
        Zstd.fail("match exceeds the expected output")
      inline if wide then
        copySequence(literals, litPos, ll, out, op, offset, ml, outEnd)
      else
        System.arraycopy(literals, litPos, out, op, ll)
        Lz77.copyMatch(out, matchPos, offset, ml)
      litPos += ll
      op = matchPos + ml
      s += 1

    while s < nbSeq do
      var at    = 0
      var total = 0
      while s < nbSeq - 1 && {
          // The word to load ends with the byte that holds the next bit
          at = (bitPos >> 3) - 7
          at >= 0
        } && {
          // The fields of an entry are wide enough to add
          val sum = llT(llState) + mlT(mlState) + ofT(ofState)
          total = SeqTables.extraBits(sum) + SeqTables.stateBits(sum)
          total <= 56
        }
      do
        val llE  = llT(llState)
        val mlE  = mlT(mlState)
        val ofE  = ofT(ofState)
        val word = Word8.le64(src, start + at)
        // Unread bits in the word, at least 56
        val avail = 56 + (bitPos & 7)
        bitPos -= total
        // The state bits come last, so they are the low ones. Taking them from that end, the next
        // states don't wait for the lengths of the value fields
        val states = word >>> (avail - total)
        val ofN    = SeqTables.stateBits(ofE)
        val mlN    = SeqTables.stateBits(mlE)
        ofState = SeqTables.nextState(ofE) + lowBits(states, ofN)
        mlState = SeqTables.nextState(mlE) + lowBits(states >>> ofN, mlN)
        llState =
          SeqTables.nextState(llE) + lowBits(states >>> (ofN + mlN), SeqTables.stateBits(llE))
        val ofBits = SeqTables.extraBits(ofE)
        val mlBits = SeqTables.extraBits(mlE)
        val llBits = SeqTables.extraBits(llE)
        val ofAt   = avail - ofBits
        val mlAt   = ofAt - mlBits
        val llAt   = mlAt - llBits
        execute(
          SeqTables.base(ofE) + lowBits(word >>> ofAt, ofBits),
          SeqTables.base(mlE).toInt + lowBits(word >>> mlAt, mlBits),
          SeqTables.base(llE).toInt + lowBits(word >>> llAt, llBits),
          wide = true
        )
      end while
      if s < nbSeq then
        reader.bitPos = bitPos
        reader.next(llT(llState), mlT(mlState), ofT(ofState), s == nbSeq - 1)
        bitPos = reader.bitPos
        llState = reader.llState
        mlState = reader.mlState
        ofState = reader.ofState
        execute(reader.offsetValue, reader.matchLength, reader.literalLength, wide = false)
    end while
    if bitPos != 0 then
      Zstd.fail("sequence bitstream has the wrong length")
    (litPos.toLong << 32) | (op & 0xffffffffL)

  end decode

  /** The low n (<= 31) bits of v */
  private inline def lowBits(v: Long, n: Int): Int = (v & ~(-1L << n)).toInt

  private def copySequence(
      literals: Array[Byte],
      litPos: Int,
      ll: Int,
      out: Array[Byte],
      op: Int,
      offset: Int,
      ml: Int,
      outEnd: Int
  ): Unit =
    WideCopy.literal(literals, litPos, out, op, ll, outEnd)
    WideCopy.matchCopy(out, op + ll, offset, ml, outEnd)

  /** The offset of a sequence, updating the repeat offsets */
  private def resolveOffset(offsetValue: Long, ll: Int, rep: Array[Int]): Int =
    if offsetValue > 3 then
      val o = offsetValue - 3
      if o > Int.MaxValue then
        Zstd.fail("offset is too large")
      rep(2) = rep(1)
      rep(1) = rep(0)
      rep(0) = o.toInt
      o.toInt
    else
      var idx = offsetValue.toInt
      if ll == 0 then
        idx += 1
      if idx == 1 then
        rep(0)
      else
        val o =
          idx match
            case 2 =>
              rep(1)
            case 3 =>
              rep(2)
            case _ =>
              rep(0) - 1
        if idx != 2 then
          rep(2) = rep(1)
        rep(1) = rep(0)
        rep(0) = o
        o

end ZstdSequences

/** Reads whole sequences from `src[start, end)` byte by byte, wherever they are in the stream */
private[codec] final class SequenceReader(src: Array[Byte], start: Int, end: Int):
  /** The number of unread bits; negative after reading past the start, which gives zeros */
  var bitPos: Int        = BackwardBitReader.bitCount(src, start, end)
  var llState: Int       = 0
  var mlState: Int       = 0
  var ofState: Int       = 0
  var offsetValue: Long  = 0L
  var matchLength: Int   = 0
  var literalLength: Int = 0

  def read(n: Int): Int =
    bitPos -= n
    BackwardBitReader.bitsAt(src, start, bitPos, n)

  /** Reads the sequence of the given table entries, and the next states unless it is the last */
  def next(llE: Long, mlE: Long, ofE: Long, last: Boolean): Unit =
    offsetValue = SeqTables.base(ofE) + read(SeqTables.extraBits(ofE))
    matchLength = SeqTables.base(mlE).toInt + read(SeqTables.extraBits(mlE))
    literalLength = SeqTables.base(llE).toInt + read(SeqTables.extraBits(llE))
    if !last then
      llState = SeqTables.nextState(llE) + read(SeqTables.stateBits(llE))
      mlState = SeqTables.nextState(mlE) + read(SeqTables.stateBits(mlE))
      ofState = SeqTables.nextState(ofE) + read(SeqTables.stateBits(ofE))

end SequenceReader
