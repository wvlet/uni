package wvlet.uni.io.codec

/**
  * One of the three kinds of codes in the sequences section. The entries of its FSE tables hold, on
  * top of the state fields of [[FseTable]], what a sequence needs:
  *
  *   - bits 24-31: the number of extra value bits to read
  *   - bits 32-63: the value's base, as an unsigned 32-bit number
  *
  * @param bases
  *   the value's base of each code
  * @param bits
  *   the number of extra value bits of each code
  * @param maxLog
  *   the largest accuracy log of a table
  * @param default
  *   the probabilities of the predefined table
  */
private[codec] final class SeqCodes(
    bases: Array[Int],
    bits: Array[Int],
    val maxLog: Int,
    default: Array[Int],
    defaultLog: Int
):
  def maxSymbol: Int = values.length - 1

  /** The value fields of each code's entries, see [[FseTable.build]] */
  val values: Array[Long] =
    Array.tabulate(bases.length) { c =>
      (bits(c).toLong << 24) | ((bases(c) & 0xffffffffL) << 32)
    }

  /** The predefined table. Shared by all decoders, which only read it */
  val predefined: FseTable = FseTable.build(default, default.length, defaultLog, values)

end SeqCodes

private[codec] object SeqCodes:
  val LiteralLength: SeqCodes = SeqCodes(Zstd.LLBase, Zstd.LLBits, 9, Zstd.LLDefault, 6)
  val MatchLength: SeqCodes   = SeqCodes(Zstd.MLBase, Zstd.MLBits, 9, Zstd.MLDefault, 6)

  /** Offset code c reads c extra bits on top of a base of 2^c */
  val Offset: SeqCodes = SeqCodes(
    Array.tabulate(32)(c => 1 << c),
    Array.tabulate(32)(c => c),
    8,
    Zstd.OFDefault,
    5
  )

  inline def extraBits(e: Long): Int = ((e >>> 24) & 0xff).toInt
  inline def base(e: Long): Long     = e >>> 32

end SeqCodes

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
    val llT     = llTable.entries
    val mlT     = mlTable.entries
    val ofT     = ofTable.entries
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
          total = SeqCodes.extraBits(sum) + FseTable.stateBits(sum)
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
        val ofN    = FseTable.stateBits(ofE)
        val mlN    = FseTable.stateBits(mlE)
        ofState = FseTable.nextState(ofE) + lowBits(states, ofN)
        mlState = FseTable.nextState(mlE) + lowBits(states >>> ofN, mlN)
        llState = FseTable.nextState(llE) + lowBits(states >>> (ofN + mlN), FseTable.stateBits(llE))
        val ofBits = SeqCodes.extraBits(ofE)
        val mlBits = SeqCodes.extraBits(mlE)
        val llBits = SeqCodes.extraBits(llE)
        val ofAt   = avail - ofBits
        val mlAt   = ofAt - mlBits
        val llAt   = mlAt - llBits
        execute(
          SeqCodes.base(ofE) + lowBits(word >>> ofAt, ofBits),
          SeqCodes.base(mlE).toInt + lowBits(word >>> mlAt, mlBits),
          SeqCodes.base(llE).toInt + lowBits(word >>> llAt, llBits),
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
    offsetValue = SeqCodes.base(ofE) + read(SeqCodes.extraBits(ofE))
    matchLength = SeqCodes.base(mlE).toInt + read(SeqCodes.extraBits(mlE))
    literalLength = SeqCodes.base(llE).toInt + read(SeqCodes.extraBits(llE))
    if !last then
      llState = FseTable.nextState(llE) + read(FseTable.stateBits(llE))
      mlState = FseTable.nextState(mlE) + read(FseTable.stateBits(mlE))
      ofState = FseTable.nextState(ofE) + read(FseTable.stateBits(ofE))

end SequenceReader
