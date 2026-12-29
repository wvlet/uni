package wvlet.uni.io.codec

/**
  * A Zstandard compressor (RFC 8878), the inverse of [[Zstd]]. Each call writes one frame with the
  * content size, which is how Parquet stores ZSTD pages.
  *
  * Matches come from hashes of the input and a check of the last offset, over a 2 MiB window. The
  * level (1 to 22, as in zstd) sets how hard the match finder works. Levels 1-3 (3 is the default)
  * use zstd's double-fast strategy: a table of 8-byte hashes finds long matches and one of 4-byte
  * hashes short ones, with no lazy search. Levels 4-9 follow hash chains of 6-byte hashes, of
  * growing depth, with a table of 4-byte hashes for shorter matches, and look one position ahead.
  * Levels 10-22 are accepted, as other writers take them, and compress as level 9. Each block gets
  * Huffman-coded literals and FSE-coded sequences, with a predefined, RLE, or custom table for each
  * sequence code, whichever is estimated smaller. A block that does not shrink is stored raw.
  */
private[uni] object ZstdCompressor:
  import Zstd.highBit

  private final val Magic      = 0xfd2fb528
  private final val WindowLog  = 21
  private final val WindowSize = 1 << WindowLog
  private final val MinMatch   = 4
  // The double-fast search steps one position further after each run of this many bytes
  private final val StepIncrease = 256
  // Literals sections shorter than this stay raw: a Huffman tree costs more than it saves
  private final val MinHuffmanLiterals = 64

  // A chain search stops at a match this long: walking further rarely found a better one
  private final val TargetLength = 32
  // Gains (see `gain`): less than any match is worth, the bits of the second and third repeat
  // offsets, what staying at the last offset is worth, and the least a match from shortTable needs
  private final val NoGain          = -100
  private final val OlderOffsetCost = 3
  private final val LastOffsetBonus = 2
  private final val MinShortGain    = 2
  final val MinLevel                = 1
  final val MaxLevel                = 22
  final val DefaultLevel            = 3

  /**
    * Match finder settings for a level: the size of the 4-byte or chain hash table (log2), how many
    * earlier positions a chain search looks at (0 for no chain), how many the search one position
    * ahead does, and that every `insertStep`-th position goes into the chains (every position of an
    * input of up to one block)
    */
  private[codec] final case class LevelParams(
      hashLog: Int,
      searchDepth: Int,
      probeDepth: Int,
      insertStep: Int
  )

  private[codec] def params(level: Int): LevelParams =
    level match
      case 1 | 2 | 3 =>
        // Double fast (findSequencesFast): 4-byte hashes in 2^15 slots, 8-byte ones in 2^16.
        // Tables twice as large are slower and don't make Parquet pages smaller
        LevelParams(15, 0, 0, 0)
      case 4 =>
        LevelParams(17, 3, 1, 3)
      case 5 =>
        LevelParams(17, 4, 3, 3)
      case 6 =>
        LevelParams(17, 6, 3, 3)
      case 7 =>
        LevelParams(18, 12, 6, 2)
      case 8 =>
        LevelParams(18, 32, 12, 1)
      case _ =>
        // 9 and above: deeper chains found matches far back that break the repeat offsets, and
        // made files larger and 4-30x slower to write without optimal parsing
        LevelParams(18, 56, 20, 1)

  def compress(src: Array[Byte], len: Int, level: Int = DefaultLevel): Array[Byte] =
    require(
      level >= MinLevel && level <= MaxLevel,
      s"ZSTD level must be ${MinLevel} to ${MaxLevel}: ${level}"
    )
    val out = ByteBuf(len / 2 + 32)
    writeFrameHeader(len, out)
    if len == 0 then
      // One empty raw block, marked last
      writeBlockHeader(last = true, blockType = 0, size = 0, out)
    else
      val state = FrameState(src, len, params(level))
      var pos   = 0
      while pos < len do
        val end = math.min(pos + Zstd.MaxBlockSize, len)
        state.writeBlock(pos, end, last = end == len, out)
        pos = end
    out.toByteArray

  private def writeFrameHeader(len: Int, out: ByteBuf): Unit =
    out.writeIntLE(Magic)
    if len <= WindowSize then
      // Single segment: the window is the content, and the content size is required
      if len < 256 then
        out.writeByte(0x20)
        out.writeByte(len)
      else if len < 65536 + 256 then
        out.writeByte(
          (
            1 << 6
          ) | 0x20
        )
        val v = len - 256
        out.writeByte(v)
        out.writeByte(v >>> 8)
      else
        out.writeByte(
          (
            2 << 6
          ) | 0x20
        )
        out.writeIntLE(len)
    else
      // A window descriptor (exponent only), then a 4-byte content size
      out.writeByte(2 << 6)
      out.writeByte(
        (
          WindowLog - 10
        ) << 3
      )
      out.writeIntLE(len)
    end if

  end writeFrameHeader

  private[codec] def writeBlockHeader(
      last: Boolean,
      blockType: Int,
      size: Int,
      out: ByteBuf
  ): Unit =
    val h =
      (
        if last then
          1
        else
          0
      ) | (blockType << 1) | (size << 3)
    out.writeByte(h)
    out.writeByte(h >>> 8)
    out.writeByte(h >>> 16)

  // ---- Sequence codes (RFC 8878 section 3.1.1.3.2.1.1) ----

  private val LLCodeTable: Array[Int] =
    Array.tabulate(64) { v =>
      var c = 0
      while c + 1 < Zstd.LLBase.length && Zstd.LLBase(c + 1) <= v do
        c += 1
      c
    }

  private val MLCodeTable: Array[Int] =
    Array.tabulate(128) { v =>
      var c = 0
      while c + 1 < Zstd.MLBase.length && Zstd.MLBase(c + 1) <= v + 3 do
        c += 1
      c
    }

  // For literal lengths below 64: the code, the number of extra bits << 8, and the baseline << 16
  private val LLInfo: Array[Int] =
    Array.tabulate(64) { v =>
      val c = LLCodeTable(v)
      c | (Zstd.LLBits(c) << 8) | (Zstd.LLBase(c) << 16)
    }

  // The same for match lengths below 128
  private val MLInfo: Array[Int] =
    Array.tabulate(128) { v =>
      if v < 3 then
        0
      else
        val c = MLCodeTable(v - 3)
        c | (Zstd.MLBits(c) << 8) | (Zstd.MLBase(c) << 16)
    }

  /**
    * A sequence in one long: the literal length, the match length (18 bits each: a block holds at
    * most 128 KiB), and the offset value (1 to 3 for a repeat code, else the offset + 3)
    */
  private inline def packSequence(ll: Int, ml: Int, ofValue: Int): Long =
    ll.toLong | (ml.toLong << 18) | (ofValue.toLong << 36)

  private[codec] inline def llCode(ll: Int): Int =
    if ll < 64 then
      LLCodeTable(ll)
    else
      highBit(ll) + 19

  private[codec] inline def mlCode(ml: Int): Int =
    val v = ml - 3
    if v < 128 then
      MLCodeTable(v)
    else
      highBit(v) + 36

  /** The match finder and block encoder for one frame */
  private final class FrameState(src: Array[Byte], len: Int, p: LevelParams):
    private val useChain = p.searchDepth > 0

    /** A table of positions, no larger than the input needs. An empty slot is position 0. */
    private def newTable(log: Int): Array[Int] =
      new Array[Int](1 << math.max(8, math.min(log, highBit(math.max(1, len)) + 1)))

    // Levels 1-3: the last position of each 4-byte and each 8-byte hash, as zstd's double-fast
    // strategy keeps them. Levels 4-9: `chainHeads` and `chain` link the positions with the same
    // 6-byte hash, newest first, and `shortTable` finds matches of 4 and 5 bytes.
    private val shortTable = newTable(math.min(p.hashLog, 15))
    private val longTable  =
      if useChain then
        null
      else
        newTable(p.hashLog + 1)

    private val chainHeads =
      if useChain then
        newTable(p.hashLog)
      else
        null

    // chain(i & mask) is the position before i in its chain, where the mask is the length - 1. It
    // covers the window (or the input, if smaller), and matches stay within it, so no entry read
    // was overwritten.
    private val chain =
      if useChain then
        new Array[Int](1 << math.min(WindowLog, highBit(math.max(255, len - 1)) + 1))
      else
        null

    // A hash keeps the high bits of a product: as many as the table's size needs
    private val shortShift = 1 + Integer.numberOfLeadingZeros(shortTable.length)
    private val chainShift =
      if useChain then
        1 + java.lang.Long.numberOfLeadingZeros(chainHeads.length)
      else
        0

    // A small input has few positions to match, so it needs all of them in the chains
    private val insertStep =
      if len <= Zstd.MaxBlockSize then
        1
      else
        p.insertStep

    // The next position to add to the chains
    private var hashedUpTo = 0

    private val rep      = Array(1, 4, 8)
    private val savedRep = new Array[Int](3)

    private val blockCap = math.min(len, Zstd.MaxBlockSize)
    // With room for WideCopy to write past the end
    private val literals = new Array[Byte](blockCap + 16)
    private var litSize  = 0
    private val maxSeq   = blockCap / MinMatch + 1
    // Sequences packed by packSequence
    private val seqs  = new Array[Long](maxSeq)
    private var nbSeq = 0
    // Filled by packSequences when a block is encoded
    private val seqCodes = new Array[Int](maxSeq)
    private val seqExtra = new Array[Long](maxSeq)
    private val llCounts = new Array[Int](Zstd.LLBase.length)
    private val mlCounts = new Array[Int](Zstd.MLBase.length)
    private val ofCounts = new Array[Int](32)

    private val body = ByteBuf(blockCap / 2 + 64)

    // Not inline: an inline def calling the JVM's Java Word8 crashes the Scala 3 compiler
    private def load32(i: Int): Int = Word8.le32(src, i)

    private def load64(i: Int): Long = Word8.le64(src, i)

    /** The match length between `a` and a later `b`, with `b` + length at most `limit` */
    private def matchLength(a: Int, b: Int, limit: Int): Int = Word8.matchLength(src, a, b, limit)

    def writeBlock(start: Int, end: Int, last: Boolean, out: ByteBuf): Unit =
      val size = end - start
      if isRun(start, end) then
        writeBlockHeader(last, blockType = 1, size, out)
        out.writeByte(src(start))
      else
        System.arraycopy(rep, 0, savedRep, 0, 3)
        if useChain then
          findSequencesChain(start, end)
        else
          findSequencesFast(start, end)
        body.reset()
        writeLiterals(body)
        writeSequences(body)
        if body.size < size then
          writeBlockHeader(last, blockType = 2, body.size, out)
          out.write(body)
        else
          // Stored raw: the decoder's repeat offsets do not change
          System.arraycopy(savedRep, 0, rep, 0, 3)
          writeBlockHeader(last, blockType = 0, size, out)
          out.write(src, start, size)

    private def isRun(start: Int, end: Int): Boolean =
      val b = src(start)
      var i = start + 1
      while i < end && src(i) == b do
        i += 1
      i == end && end - start > 1

    // ---- Match finding ----

    /**
      * The match finder of levels 4-9: the best match in the hash chain of a position, unless the
      * next position has a better one
      */
    private def findSequencesChain(start: Int, end: Int): Unit =
      litSize = 0
      nbSeq = 0
      var anchor = start
      // Position 0 has nothing before it
      var ip = math.max(1, start)
      // Leaves room for the 8-byte loads at ip and the two positions after it
      val ilimit = end - 10
      while ip <= ilimit do
        val r0 = rep(0)
        if ip > anchor && repeats(ip, r0) then
          // The last offset again: the cheapest match to encode
          val m = MinMatch + matchLength(ip - r0 + MinMatch, ip + MinMatch, end)
          addSequence(anchor, ip, r0, m)
          ip += m
          anchor = ip
        else if repeatsNext(ip, r0, afterMatch = ip == anchor) then
          // The last offset again, after one literal
          val m = 6 + matchLength(ip + 7 - r0, ip + 7, end)
          addSequence(anchor, ip + 1, r0, m)
          ip += 1 + m
          anchor = ip
        else
          var best = search(ip, end, p.searchDepth, NoGain, lastOffsetBonus = 0)
          if best == 0L then
            // Step faster through data that does not match
            ip += 1 + (
              (
                ip - anchor
              ) >>> 6
            )
          else
            // Lazy matching: a match starting a little later may be worth more
            var pos  = ip
            var look = true
            while look && pos < ilimit do
              val next = search(pos + 1, end, p.probeDepth, gain(best) + 4, LastOffsetBonus)
              if next == 0L then
                look = false
              else
                pos += 1
                best = next
            var m = matchLen(best)
            var c = pos - matchOffset(best)
            // Extend the match backward over pending literals
            while pos > anchor && c > 0 && src(pos - 1) == src(c - 1) do
              pos -= 1
              c -= 1
              m += 1
            addSequence(anchor, pos, pos - c, m)
            ip = pos + m
            anchor = ip
          end if
        end if
      end while
      copyLiterals(anchor, end - anchor)

    end findSequencesChain

    private def repeats(ip: Int, offset: Int): Boolean =
      ip >= offset && load32(ip - offset) == load32(ip)

    /**
      * True if enough bytes repeat at the last offset from the next position to take that match
      * without a search. Seven bytes are. Six are when no older offset matches at `ip`, since that
      * one may be the better one to stay at: in a column of increasing integers it saves a literal
      * per value.
      */
    private def repeatsNext(ip: Int, r0: Int, afterMatch: Boolean): Boolean =
      ip + 1 >= r0 && {
        val diff = load64(ip + 1 - r0) ^ load64(ip + 1)
        diff << 8 == 0L ||
        (diff << 16 == 0L && !afterMatch && !repeats(ip, rep(1)) && !repeats(ip, rep(2)))
      }

    /**
      * zstd's double-fast match finder, for levels 1-3. Each position is looked up in a table of
      * 8-byte hashes and one of 4-byte hashes. At each one, the last offset is tried at the next
      * position, then an 8-byte match, then a 4-byte one, unless the next position has a longer
      * 8-byte match. There is no lazy search, since the long table already finds the long matches
      * lazy matching would.
      *
      * An empty table slot is 0, the first position: every candidate is compared with the input, so
      * an empty slot at worst finds a real match there.
      */
    private def findSequencesFast(start: Int, end: Int): Unit =
      litSize = 0
      nbSeq = 0
      // C2 keeps locals in registers, so the loops read no field
      val src        = this.src
      val shortTable = this.shortTable
      val longTable  = this.longTable
      val shortShift = this.shortShift
      val longShift  = 1 + java.lang.Long.numberOfLeadingZeros(longTable.length)

      inline def shortHash(v: Long): Int =
        (
          v.toInt * 0x9e3779b1
        ) >>> shortShift
      inline def longHash(v: Long): Int =
        (
          (
            v * 0xcf1bbcdcb7a56463L
          ) >>> longShift
        ).toInt

      // The last offset, which rep(0) also holds
      var r1     = rep(0)
      var anchor = start
      // Position 0 has nothing before it
      var ip = math.max(1, start)
      // Leaves room for the 8-byte loads at ip and ip + 1
      val ilimit = end - 9
      while ip < ilimit do
        // The search keeps the next position's word, hash, and candidate, so that its loads don't
        // wait for this position's comparisons
        var ip1       = ip + 1
        var step      = 1
        var nextStep  = ip + StepIncrease
        var v         = load64(ip)
        var h         = longHash(v)
        var c         = longTable(h)
        var at        = ip
        var offset    = 0
        var m         = 0
        var searching = true
        while searching do
          val hs = shortHash(v)
          val cs = shortTable(hs)
          longTable(h) = ip
          shortTable(hs) = ip
          val v1 = load64(ip1)
          if ip + 1 - r1 >= 0 && load32(ip + 1 - r1) == (
              v >>> 8
            ).toInt
          then
            // The last offset again: the cheapest match to encode
            at = ip + 1
            offset = r1
            m = MinMatch + matchLength(at - r1 + MinMatch, at + MinMatch, end)
            searching = false
          else
            val h1 = longHash(v1)
            val c1 = longTable(h1)
            if load64(c) == v && ip - c <= WindowSize then
              at = ip
              offset = ip - c
              m = 8 + matchLength(c + 8, ip + 8, end)
              searching = false
            else if load32(cs) == v.toInt && ip - cs <= WindowSize then
              at = ip
              offset = ip - cs
              m = MinMatch + matchLength(cs + MinMatch, ip + MinMatch, end)
              if load64(c1) == v1 && ip1 - c1 <= WindowSize then
                val m1 = 8 + matchLength(c1 + 8, ip1 + 8, end)
                if m1 > m then
                  at = ip1
                  offset = ip1 - c1
                  m = m1
              searching = false
            else
              // Step faster through data that does not match
              if ip1 >= nextStep then
                step += 1
                nextStep += StepIncrease
              ip = ip1
              ip1 += step
              v = v1
              h = h1
              c = c1
              if ip1 > ilimit then
                searching = false
            end if
            // Not after a long step: this position would hide a closer one
            if m > 0 && step < 4 then
              longTable(h1) = ip1
          end if
        end while
        if m == 0 then
          // The end of the block
          ip = ilimit
        else
          val found = ip
          if offset != r1 then
            // Extend the match backward over pending literals
            while at > anchor && at > offset && src(at - 1) == src(at - offset - 1) do
              at -= 1
              m += 1
          val ll = at - anchor
          WideCopy.literal(src, anchor, literals, litSize, ll, literals.length)
          litSize += ll
          // Only the last offset is written as a repeat code: the older two rarely match
          if offset == r1 && ll > 0 then
            seqs(nbSeq) = packSequence(ll, m, 1)
          else
            seqs(nbSeq) = packSequence(ll, m, offset + 3)
            rep(2) = rep(1)
            rep(1) = r1
            rep(0) = offset
            r1 = offset
          nbSeq += 1
          ip = at + m
          anchor = ip
          if ip < ilimit then
            // Positions inside the match, so later data finds it
            val va = load64(found + 2)
            longTable(longHash(va)) = found + 2
            shortTable(shortHash(va)) = found + 2
            val vb = load64(ip - 2)
            longTable(longHash(vb)) = ip - 2
            shortTable(shortHash(vb >>> 8)) = ip - 1
        end if
      end while
      copyLiterals(anchor, end - anchor)

    end findSequencesFast

    // A match packed as (length << 32) | offset; 0 for none
    private inline def matchLen(m: Long): Int =
      (
        m >>> 32
      ).toInt

    private inline def matchOffset(m: Long): Int = m.toInt

    /** What a match is worth, as zstd's lazy matching counts it: 4 per byte, minus its offset */
    private def gain(m: Long): Int = 4 * matchLen(m) - offsetCost(matchOffset(m))

    /** About the bits an offset takes: a repeat offset is a short code, others take their bits */
    private def offsetCost(off: Int): Int =
      if off == rep(0) then
        1
      else if off == rep(1) || off == rep(2) then
        OlderOffsetCost
      else
        highBit(off + 1)

    /**
      * The best match at `ip`, ending by `end`, that is worth more than `minGain`; 0 for none.
      * Looks at the repeat offsets, then at up to `depth` positions of the chain, and adds the
      * positions up to `ip` to the chains. A match at the last offset gets `lastOffsetBonus`, since
      * switching to another offset makes the next matches cost more too.
      */
    private def search(ip: Int, end: Int, depth: Int, minGain: Int, lastOffsetBonus: Int): Long =
      addToChains(ip)
      val v64      = load64(ip)
      val v        = v64.toInt
      var bestGain = minGain
      var offset   = 0
      // Only a longer match can be worth more than minGain, so most candidates fail on one
      // comparison of the 4 bytes that end where such a match must reach
      var best = math.max(
        MinMatch - 1,
        (
          minGain - lastOffsetBonus
        ) >> 2
      )
      var r = 0
      while r < 3 do
        val c = ip - rep(r)
        if c >= 0 && load32(c) == v then
          val m    = MinMatch + matchLength(c + MinMatch, ip + MinMatch, end)
          val cost =
            if r == 0 then
              1 - lastOffsetBonus
            else
              OlderOffsetCost
          if m > best && 4 * m - cost > bestGain then
            best = m
            offset = ip - c
            bestGain = 4 * m - cost
        r += 1

      val chain = this.chain
      val mask  = chain.length - 1
      val h     = chainHash(v64)
      var c     = chainHeads(h)
      chain(ip & mask) = c
      chainHeads(h) = ip
      hashedUpTo = ip + 1

      val maxDist = math.min(WindowSize, mask)
      var left    =
        if best >= TargetLength || ip + best >= end then
          0
        else
          depth
      if left > 0 then
        var tail = load32(ip + best - 3)
        while left > 0 && ip - c <= maxDist do
          if load32(c + best - 3) == tail then
            val m = matchLength(c, ip, end)
            // A far match must be long enough to pay for its offset
            val g = 4 * m - highBit(ip - c + 1)
            if m > best && g > bestGain then
              best = m
              offset = ip - c
              bestGain = g
              if best >= TargetLength || ip + best >= end then
                left = 0
              else
                tail = load32(ip + best - 3)
          left -= 1
          val next = chain(c & mask)
          if next < c then
            c = next
          else
            // The end of the chain
            left = 0
      end if

      val hs = shortHash(v)
      val cs = shortTable(hs)
      shortTable(hs) = ip
      if best == MinMatch - 1 && load32(cs) == v && ip - cs <= maxDist then
        val m = MinMatch + matchLength(cs + MinMatch, ip + MinMatch, end)
        val g = 4 * m - highBit(ip - cs + 1)
        if g > bestGain && g >= MinShortGain then
          best = m
          offset = ip - cs
      if offset == 0 then
        0L
      else
        (
          best.toLong << 32
        ) | offset

    end search

    private inline def shortHash(v: Int): Int =
      (
        v * 0x9e3779b1
      ) >>> shortShift

    private inline def chainHash(v: Long): Int =
      (
        (
          (
            v << 16
          ) * 0xcf1bbcdcb7a56463L
        ) >>> chainShift
      ).toInt

    /** Adds the positions from `hashedUpTo` to `to` (exclusive) to the chains */
    private def addToChains(to: Int): Unit =
      val from = hashedUpTo
      if to - from > 384 then
        // In a long match, the positions near its ends are enough
        addToChains(from, from + 96)
        addToChains(to - 32, to)
      else if from < to then
        addToChains(from, to)
      hashedUpTo = math.max(from, to)

    private def addToChains(from: Int, to: Int): Unit =
      val heads = chainHeads
      val chain = this.chain
      val mask  = chain.length - 1
      val step  = insertStep
      var i     = from
      while i < to do
        val h = chainHash(load64(i))
        chain(i & mask) = heads(h)
        heads(h) = i
        i += step

    private def copyLiterals(from: Int, n: Int): Unit =
      System.arraycopy(src, from, literals, litSize, n)
      litSize += n

    private def addSequence(anchor: Int, at: Int, offset: Int, matchLen: Int): Unit =
      val ll = at - anchor
      copyLiterals(anchor, ll)
      // Choose a repeat code when the offset is one of the last three, as the decoder resolves it
      val ofValue =
        if ll > 0 then
          if offset == rep(0) then
            1
          else if offset == rep(1) then
            2
          else if offset == rep(2) then
            3
          else
            offset + 3
        else if offset == rep(1) then
          1
        else if offset == rep(2) then
          2
        else if offset == rep(0) - 1 then
          3
        else
          offset + 3
      updateRep(ofValue, ll)
      seqs(nbSeq) = packSequence(ll, matchLen, ofValue)
      nbSeq += 1

    /** Updates the repeat offsets exactly as [[ZstdSequences]] does */
    private def updateRep(ofValue: Int, ll: Int): Unit =
      if ofValue > 3 then
        rep(2) = rep(1)
        rep(1) = rep(0)
        rep(0) = ofValue - 3
      else
        val idx =
          if ll == 0 then
            ofValue + 1
          else
            ofValue
        if idx != 1 then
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

    // ---- Literals section ----

    private def writeLiterals(out: ByteBuf): Unit =
      val n = litSize
      if n == 0 then
        writeRawLiteralsHeader(0, 0, out)
      else
        val counts   = HuffmanEncoder.histogram(literals, n)
        var distinct = 0
        var maxSym   = 0
        var i        = 0
        while i < 256 do
          if counts(i) > 0 then
            distinct += 1
            maxSym = i
          i += 1
        if distinct == 1 then
          writeRawLiteralsHeader(1, n, out)
          out.writeByte(literals(0))
        else if n < MinHuffmanLiterals || !writeHuffmanLiterals(counts, maxSym, out) then
          writeRawLiteralsHeader(0, n, out)
          out.write(literals, 0, n)

    /** The header of raw (type 0) or RLE (type 1) literals */
    private def writeRawLiteralsHeader(litType: Int, n: Int, out: ByteBuf): Unit =
      if n < 32 then
        out.writeByte(litType | (n << 3))
      else if n < 4096 then
        out.writeByte(
          litType | (1 << 2) | (
            (
              n & 0xf
            ) << 4
          )
        )
        out.writeByte(n >>> 4)
      else
        out.writeByte(
          litType | (3 << 2) | (
            (
              n & 0xf
            ) << 4
          )
        )
        out.writeByte(n >>> 4)
        out.writeByte(n >>> 12)

    /** Writes Huffman-coded literals. False, writing nothing, when they would not be smaller. */
    private def writeHuffmanLiterals(counts: Array[Int], maxSym: Int, out: ByteBuf): Boolean =
      val n         = litSize
      val lengths   = HuffmanEncoder.codeLengths(counts, maxSym + 1, HuffmanEncoder.MaxBits)
      val start     = out.size
      val single    = n <= 1023
      val sizeBytes =
        if single then
          3
        else if n <= 16383 then
          4
        else
          5
      out.reserve(sizeBytes)
      var bits = 0L
      var s    = 0
      while s <= maxSym do
        bits += counts(s).toLong * lengths(s)
        s += 1
      // Raw literals would take n bytes plus a header of up to 3 bytes
      val limit = n + 3
      if (
          bits >>> 3
        ) + sizeBytes >= limit || !HuffmanEncoder.writeTree(lengths, maxSym, out)
      then
        out.truncate(start)
        false
      else
        val codes = HuffmanEncoder.codes(lengths, maxSym + 1)
        if single then
          HuffmanEncoder.encodeStream(literals, 0, n, codes, out)
        else
          val seg =
            (
              n + 3
            ) / 4
          val jump = out.reserve(6)
          var k    = 0
          while k < 4 do
            val from = out.size
            HuffmanEncoder.encodeStream(literals, k * seg, math.min(seg, n - k * seg), codes, out)
            // A block holds at most 128 KiB of literals, so each of four streams stays under the
            // jump table's 64 KiB limit even at 11 bits per literal
            if k < 3 then
              val size = out.size - from
              out.array(jump + 2 * k) = size.toByte
              out.array(jump + 2 * k + 1) =
                (
                  size >>> 8
                ).toByte
            k += 1
        val compSize = out.size - start - sizeBytes
        if sizeBytes + compSize >= limit then
          out.truncate(start)
          false
        else
          // The type (2), the size format, and both sizes, which take 10, 14, or 18 bits each
          val header =
            sizeBytes match
              case 3 =>
                2L | (n.toLong << 4) | (compSize.toLong << 14)
              case 4 =>
                2L | (2L << 2) | (n.toLong << 4) | (compSize.toLong << 18)
              case _ =>
                2L | (3L << 2) | (n.toLong << 4) | (compSize.toLong << 22)
          var i = 0
          while i < sizeBytes do
            out.array(start + i) =
              (
                header >>> (8 * i)
              ).toByte
            i += 1
          true
        end if
      end if

    end writeHuffmanLiterals

    // ---- Sequences section ----

    private def writeSequences(out: ByteBuf): Unit =
      if nbSeq < 128 then
        out.writeByte(nbSeq)
      else if nbSeq < 0x7f00 then
        out.writeByte(
          (
            nbSeq >>> 8
          ) + 128
        )
        out.writeByte(nbSeq)
      else
        out.writeByte(255)
        val v = nbSeq - 0x7f00
        out.writeByte(v)
        out.writeByte(v >>> 8)
      if nbSeq > 0 then
        val extraTotal = packSequences()
        val modesPos   = out.size
        out.writeByte(0)
        val (llMode, llTable) = SeqTableChoice.choose(
          llCounts,
          nbSeq,
          9,
          Zstd.LLDefault,
          6,
          SeqTableChoice.LLPredefined,
          out
        )
        val (ofMode, ofTable) = SeqTableChoice.choose(
          ofCounts,
          nbSeq,
          8,
          Zstd.OFDefault,
          5,
          SeqTableChoice.OFPredefined,
          out
        )
        val (mlMode, mlTable) = SeqTableChoice.choose(
          mlCounts,
          nbSeq,
          9,
          Zstd.MLDefault,
          6,
          SeqTableChoice.MLPredefined,
          out
        )
        out.array(modesPos) =
          (
            (
              llMode << 6
            ) | (ofMode << 4) | (mlMode << 2)
          ).toByte

        encodeSequences(llTable, ofTable, mlTable, extraTotal, out)
      end if

    end writeSequences

    /**
      * Fills `seqCodes` (the three codes and the number of extra bits, a byte each) and `seqExtra`
      * (the extra bits: literal length, match length, offset), and counts the codes. Returns the
      * number of extra bits of all sequences.
      */
    private def packSequences(): Long =
      val llC = llCounts
      val mlC = mlCounts
      val ofC = ofCounts
      java.util.Arrays.fill(llC, 0)
      java.util.Arrays.fill(mlC, 0)
      java.util.Arrays.fill(ofC, 0)
      val in     = seqs
      val codes  = seqCodes
      val extras = seqExtra
      val llInfo = LLInfo
      val mlInfo = MLInfo
      val n      = nbSeq
      var total  = 0L
      var i      = 0
      while i < n do
        val s  = in(i)
        val ll = s.toInt & 0x3ffff
        val ml =
          (
            s >>> 18
          ).toInt & 0x3ffff
        val of =
          (
            s >>> 36
          ).toInt
        val ofc = highBit(of)
        if ll < 64 && ml < 128 then
          val l      = llInfo(ll)
          val m      = mlInfo(ml)
          val llBits =
            (
              l >>> 8
            ) & 0xff
          val lmBits =
            llBits + (
              (
                m >>> 8
              ) & 0xff
            )
          val bits = lmBits + ofc
          llC(l & 0xff) += 1
          mlC(m & 0xff) += 1
          ofC(ofc) += 1
          extras(i) =
            (
              ll - (l >>> 16)
            ).toLong | (
              (
                ml - (m >>> 16)
              ).toLong << llBits
            ) |
              (
                (
                  of - (1 << ofc)
                ).toLong << lmBits
              )
          codes(i) =
            (
              l & 0xff
            ) | (
              (
                m & 0xff
              ) << 8
            ) | (ofc << 16) | (bits << 24)
          total += bits
        else
          val llc    = llCode(ll)
          val mlc    = mlCode(ml)
          val llBits = Zstd.LLBits(llc)
          val lmBits = llBits + Zstd.MLBits(mlc)
          val bits   = lmBits + ofc
          llC(llc) += 1
          mlC(mlc) += 1
          ofC(ofc) += 1
          extras(i) =
            (
              ll - Zstd.LLBase(llc)
            ).toLong |
              (
                (
                  ml - Zstd.MLBase(mlc)
                ).toLong << llBits
              ) | (
                (
                  of - (1 << ofc)
                ).toLong << lmBits
              )
          codes(i) = llc | (mlc << 8) | (ofc << 16) | (bits << 24)
          total += bits
        end if
        i += 1
      end while
      total

    end packSequences

    /**
      * Writes the sequences bitstream. The bit container and the tables live in local variables, so
      * the JIT keeps them in registers. Each flush stores 8 bytes and keeps the bits of the last
      * partial byte, so it needs no branch. At most 7 bits are pending after one, which leaves room
      * for the three state updates (at most 26 bits) and 30 extra bits.
      */
    private def encodeSequences(
        llTable: FseCTable,
        ofTable: FseCTable,
        mlTable: FseCTable,
        extraTotal: Long,
        out: ByteBuf
    ): Unit =
      val maxBytes =
        (
          (
            extraTotal + 27L * nbSeq
          ) >>> 3
        ).toInt + 24
      val from     = out.reserve(maxBytes)
      val buf      = out.array
      val codes    = seqCodes
      val extras   = seqExtra
      val llStates = llTable.stateTable
      val llSym    = llTable.symbols
      val ofStates = ofTable.stateTable
      val ofSym    = ofTable.symbols
      val mlStates = mlTable.stateTable
      val mlSym    = mlTable.symbols
      var pos      = from

      val last      = nbSeq - 1
      val lastCodes = codes(last)
      var llS       = llTable.initState(lastCodes & 0xff)
      var mlS       = mlTable.initState(
        (
          lastCodes >>> 8
        ) & 0xff
      )
      var ofS = ofTable.initState(
        (
          lastCodes >>> 16
        ) & 0xff
      )
      var container = extras(last)
      var bits      = lastCodes >>> 24
      Word8.putLe64(buf, pos, container)
      pos += bits >>> 3
      container = (
        container >>> (bits & 0x38)
      )
      bits &= 7
      var i = last - 1
      while i >= 0 do
        val c = codes(i)
        // FseCTable.encode, on the locals
        val of = ofSym(
          (
            c >>> 16
          ) & 0xff
        )
        val ofNb =
          (
            ofS + (
              of >> 32
            ).toInt
          ) >> 16
        container |= (
          ofS & (
            (
              1 << ofNb
            ) - 1
          )
        ).toLong << bits
        bits += ofNb
        ofS = ofStates(
          (
            ofS >> ofNb
          ) + of.toInt
        )
        val ml = mlSym(
          (
            c >>> 8
          ) & 0xff
        )
        val mlNb =
          (
            mlS + (
              ml >> 32
            ).toInt
          ) >> 16
        container |= (
          mlS & (
            (
              1 << mlNb
            ) - 1
          )
        ).toLong << bits
        bits += mlNb
        mlS = mlStates(
          (
            mlS >> mlNb
          ) + ml.toInt
        )
        val ll   = llSym(c & 0xff)
        val llNb =
          (
            llS + (
              ll >> 32
            ).toInt
          ) >> 16
        container |= (
          llS & (
            (
              1 << llNb
            ) - 1
          )
        ).toLong << bits
        bits += llNb
        llS = llStates(
          (
            llS >> llNb
          ) + ll.toInt
        )
        val nx = c >>> 24
        if nx > 30 then
          // Rare: the extra bits don't fit after the states
          Word8.putLe64(buf, pos, container)
          pos += bits >>> 3
          container >>>= bits & 0x38
          bits &= 7
          // 31 to 63 extra bits: 24 of them first
          val x = extras(i)
          container |= (
            x & 0xffffffL
          ) << bits
          bits += 24
          Word8.putLe64(buf, pos, container)
          pos += bits >>> 3
          container >>>= bits & 0x38
          bits &= 7
          container |= (
            x >>> 24
          ) << bits
          bits += nx - 24
        else
          container |= extras(i) << bits
          bits += nx
        Word8.putLe64(buf, pos, container)
        pos += bits >>> 3
        container >>>= bits & 0x38
        bits &= 7
        i -= 1
      end while
      container |= (
        mlS & (
          (
            1 << mlTable.tableLog
          ) - 1
        )
      ).toLong << bits
      bits += mlTable.tableLog
      container |= (
        ofS & (
          (
            1 << ofTable.tableLog
          ) - 1
        )
      ).toLong << bits
      bits += ofTable.tableLog
      container |= (
        llS & (
          (
            1 << llTable.tableLog
          ) - 1
        )
      ).toLong << bits
      bits += llTable.tableLog
      // The 1 bit that marks the end
      container |= 1L << bits
      bits += 1
      Word8.putLe64(buf, pos, container)
      pos += (
        bits + 7
      ) >>> 3
      out.truncate(pos)

    end encodeSequences

  end FrameState

end ZstdCompressor

/** Picks the table mode for one kind of sequence code and writes its description */
private object SeqTableChoice:
  // Built once: the predefined tables never change
  val LLPredefined: FseCTable = FseCTable.build(Zstd.LLDefault, Zstd.LLDefault.length, 6)
  val OFPredefined: FseCTable = FseCTable.build(Zstd.OFDefault, Zstd.OFDefault.length, 5)
  val MLPredefined: FseCTable = FseCTable.build(Zstd.MLDefault, Zstd.MLDefault.length, 6)

  // log2(p) for probabilities up to the largest table (2^9)
  private val Log2: Array[Double] =
    Array.tabulate(513) { p =>
      if p == 0 then
        0.0
      else
        math.log(p.toDouble) / math.log(2.0)
    }

  /**
    * Chooses between the predefined table (mode 0), a single symbol (mode 1), and a table described
    * in the block (mode 2), writing the description of mode 2 to `out`.
    */
  def choose(
      counts: Array[Int],
      n: Int,
      maxLog: Int,
      default: Array[Int],
      defaultLog: Int,
      predefined: FseCTable,
      out: ByteBuf
  ): (Int, FseCTable) =
    var max = counts.length - 1
    while counts(max) == 0 do
      max -= 1
    var distinct = 0
    var i        = 0
    while i <= max do
      if counts(i) > 0 then
        distinct += 1
      i += 1
    if distinct == 1 then
      out.writeByte(max)
      val norm = new Array[Int](max + 1)
      norm(max) = 1
      (1, FseCTable.build(norm, max + 1, 0))
    else
      val predefinedCost =
        if max < default.length then
          cost(counts, max, default, defaultLog)
        else
          Double.MaxValue
      val log  = FseCTable.optimalLog(maxLog, n, max, distinct)
      val norm = FseCTable.normalize(counts, max, n, log, 1 << log)
      val desc = ByteBuf(64)
      FseCTable.writeNCount(norm, max + 1, log, desc)
      val custom = desc.size * 8 + cost(counts, max, norm, log)
      if predefinedCost <= custom then
        (0, predefined)
      else
        out.write(desc)
        (2, FseCTable.build(norm, max + 1, log))

  end choose

  /** The estimated bits to encode the counted symbols with a table of these probabilities */
  private def cost(counts: Array[Int], max: Int, norm: Array[Int], log: Int): Double =
    var bits = 0.0
    var s    = 0
    while s <= max do
      if counts(s) > 0 then
        val p =
          if norm(s) == -1 then
            1
          else
            norm(s)
        if p <= 0 then
          return Double.MaxValue
        bits += counts(s) * (log - Log2(p))
      s += 1
    bits

end SeqTableChoice

/**
  * Writes a bitstream that [[BackwardBitReader]] reads: bits go in from the lowest bit up, and
  * `close` adds the 1 bit that marks the end. The last bits written are the first read.
  *
  * Bits gather in a 64-bit container and leave 32 at a time, into an array of the writer's own;
  * `close` appends the stream to `out`. `sizeHint` is the expected size in bytes.
  */
private[codec] final class BackwardBitWriter(out: ByteBuf, sizeHint: Int = 64):
  private var buf       = new Array[Byte](math.max(16, sizeHint))
  private var pos       = 0
  private var container = 0L
  private var bitCount  = 0

  /** Appends the low `n` (at most 32, or up to 63 when nothing is pending) bits of `v` */
  def add(v: Long, n: Int): Unit =
    if n > 32 then
      add(v, 32)
      add(v >>> 32, n - 32)
    else
      val mask =
        (
          1L << n
        ) - 1
      container |= (
        v & mask
      ) << bitCount
      bitCount += n
      if bitCount >= 32 then
        flush32()

  private def write32(v: Int): Unit =
    val p = pos
    if p + 4 > buf.length then
      buf = java.util.Arrays.copyOf(buf, buf.length * 2)
    val b = buf
    b(p) = v.toByte
    b(p + 1) =
      (
        v >>> 8
      ).toByte
    b(p + 2) =
      (
        v >>> 16
      ).toByte
    b(p + 3) =
      (
        v >>> 24
      ).toByte
    pos = p + 4

  private def flush32(): Unit =
    write32(container.toInt)
    container >>>= 32
    bitCount -= 32

  def close(): Unit =
    add(1, 1)
    while bitCount > 0 do
      if pos == buf.length then
        buf = java.util.Arrays.copyOf(buf, buf.length * 2)
      buf(pos) = container.toByte
      pos += 1
      container >>>= 8
      bitCount -= 8
    out.write(buf, 0, pos)
    pos = 0
    container = 0L
    bitCount = 0

end BackwardBitWriter

/**
  * An FSE encoding table, built from the same normalized probabilities as the decoder's
  * [[FseTable]] (zstd's `FSE_buildCTable`). States are kept in `[size, 2 * size)`.
  */
private[codec] final class FseCTable(
    val tableLog: Int,
    private[codec] val stateTable: Array[Int],
    private[codec] val symbols: Array[Long]
):
  private inline def deltaNbBits(sym: Int): Int =
    (
      symbols(sym) >> 32
    ).toInt

  private inline def deltaFindState(sym: Int): Int = symbols(sym).toInt

  /** The state that encodes `sym` first, for the last symbol of a stream */
  def initState(sym: Int): Int =
    val nbBitsOut =
      (
        deltaNbBits(sym) + (1 << 15)
      ) >> 16
    val value =
      (
        nbBitsOut << 16
      ) - deltaNbBits(sym)
    stateTable(
      (
        value >> nbBitsOut
      ) + deltaFindState(sym)
    )

  /** Writes the bits that lead from `sym`'s state to `state`, returning `sym`'s state */
  def encode(w: BackwardBitWriter, state: Int, sym: Int): Int =
    val nbBitsOut =
      (
        state + deltaNbBits(sym)
      ) >> 16
    w.add(state, nbBitsOut)
    stateTable(
      (
        state >> nbBitsOut
      ) + deltaFindState(sym)
    )

  def flush(w: BackwardBitWriter, state: Int): Unit = w.add(state, tableLog)

end FseCTable

private[codec] object FseCTable:
  import Zstd.highBit

  def build(norm: Array[Int], numSymbols: Int, tableLog: Int): FseCTable =
    val size        = 1 << tableLog
    val mask        = size - 1
    val tableSymbol = new Array[Int](size)
    val cumul       = new Array[Int](numSymbols + 1)
    var high        = size - 1
    var s           = 0
    while s < numSymbols do
      if norm(s) == -1 then
        cumul(s + 1) = cumul(s) + 1
        tableSymbol(high) = s
        high -= 1
      else
        cumul(s + 1) = cumul(s) + norm(s)
      s += 1
    // Spread the symbols as the decoder does
    val step =
      (
        size >>> 1
      ) + (size >>> 3) + 3
    var pos = 0
    s = 0
    while s < numSymbols do
      var i = 0
      while i < norm(s) do
        tableSymbol(pos) = s
        pos =
          (
            pos + step
          ) & mask
        while pos > high do
          pos =
            (
              pos + step
            ) & mask
        i += 1
      s += 1
    val stateTable = new Array[Int](size)
    var u          = 0
    while u < size do
      val sym = tableSymbol(u)
      stateTable(cumul(sym)) = size + u
      cumul(sym) += 1
      u += 1
    val deltaNbBits    = new Array[Int](numSymbols)
    val deltaFindState = new Array[Int](numSymbols)
    var total          = 0
    s = 0
    while s < numSymbols do
      norm(s) match
        case 0 =>
          deltaNbBits(s) =
            (
              (
                tableLog + 1
              ) << 16
            ) - size
        case -1 | 1 =>
          deltaNbBits(s) =
            (
              tableLog << 16
            ) - size
          deltaFindState(s) = total - 1
          total += 1
        case n =>
          val maxBitsOut   = tableLog - highBit(n - 1)
          val minStatePlus = n << maxBitsOut
          deltaNbBits(s) =
            (
              maxBitsOut << 16
            ) - minStatePlus
          deltaFindState(s) = total - n
          total += n
      s += 1
    val symbols = new Array[Long](numSymbols)
    s = 0
    while s < numSymbols do
      symbols(s) =
        (
          deltaNbBits(s).toLong << 32
        ) | (deltaFindState(s) & 0xffffffffL)
      s += 1
    FseCTable(tableLog, stateTable, symbols)

  end build

  /** A table size for `total` symbols up to `maxSymbol` (zstd's `FSE_optimalTableLog`) */
  def optimalLog(maxLog: Int, total: Int, maxSymbol: Int, distinct: Int): Int =
    var log = maxLog
    if total > 1 then
      val maxBitsSrc = highBit(total - 1) - 2
      if maxBitsSrc < log then
        log = maxBitsSrc
    val minBits = math.min(highBit(math.max(1, total)) + 1, highBit(math.max(1, maxSymbol)) + 2)
    if minBits > log then
      log = minBits
    log = math.max(5, math.min(maxLog, log))
    while (
        1 << log
      ) < distinct && log < maxLog
    do
      log += 1
    log

  /**
    * Scales `counts` to probabilities summing to `2^log`, giving every present symbol at least 1
    * and none more than `maxProb`. Symbols absent from `counts` may get probability to reach the
    * total when every present one is at `maxProb`.
    */
  def normalize(
      counts: Array[Int],
      maxSymbol: Int,
      total: Int,
      log: Int,
      maxProb: Int
  ): Array[Int] =
    val size = 1 << log
    val norm = new Array[Int](maxSymbol + 1)
    var sum  = 0
    var s    = 0
    while s <= maxSymbol do
      val c = counts(s)
      if c > 0 then
        val p =
          (
            (
              c.toLong * size + total / 2
            ) / total
          ).toInt
        norm(s) = math.min(maxProb, math.max(1, p))
        sum += norm(s)
      s += 1
    // Usually the most probable symbol can take the whole difference, as in zstd's
    // FSE_normalizeCount; otherwise spread it one step at a time
    if sum != size then
      var largest = -1
      s = 0
      while s <= maxSymbol do
        if norm(s) > 0 && (largest < 0 || norm(s) > norm(largest)) then
          largest = s
        s += 1
      val adjusted = norm(largest) + size - sum
      if adjusted >= 1 && adjusted <= maxProb && adjusted * 2 >= norm(largest) then
        norm(largest) = adjusted
        sum = size
    // Take the excess from the most probable symbols
    while sum > size do
      var best = -1
      s = 0
      while s <= maxSymbol do
        if norm(s) > 1 && (best < 0 || norm(s) > norm(best)) then
          best = s
        s += 1
      norm(best) -= 1
      sum -= 1
    // Give the shortfall to the most frequent symbols that can take more
    while sum < size do
      var best = -1
      s = 0
      while s <= maxSymbol do
        if norm(s) < maxProb && (best < 0 || counts(s) > counts(best)) then
          best = s
        s += 1
      norm(best) += 1
      sum += 1
    norm

  end normalize

  /** Writes a table description that [[FseTable.read]] reads (zstd's `FSE_writeNCount`) */
  def writeNCount(norm: Array[Int], numSymbols: Int, log: Int, out: ByteBuf): Unit =
    var container                 = 0L
    var bitCount                  = 0
    def put(v: Int, n: Int): Unit =
      container |= (
        v.toLong & (
          (
            1L << n
          ) - 1
        )
      ) << bitCount
      bitCount += n
      while bitCount >= 8 do
        out.writeByte(container.toInt)
        container >>>= 8
        bitCount -= 8
    put(log - 5, 4)
    var remaining =
      (
        1 << log
      ) + 1
    var threshold = 1 << log
    var nbBits    = log + 1
    var symbol    = 0
    var previous0 = false
    while symbol < numSymbols && remaining > 1 do
      if previous0 then
        var start = symbol
        while symbol < numSymbols && norm(symbol) == 0 do
          symbol += 1
        while symbol >= start + 24 do
          start += 24
          put(0xffff, 16)
        while symbol >= start + 3 do
          start += 3
          put(3, 2)
        put(symbol - start, 2)
      var count = norm(symbol)
      symbol += 1
      val max =
        (
          2 * threshold - 1
        ) - remaining
      remaining -= math.abs(count)
      count += 1
      if count >= threshold then
        count += max
      put(
        count,
        nbBits -
          (
            if count < max then
              1
            else
              0
          )
      )
      previous0 = count == 1
      while remaining < threshold && threshold > 1 do
        nbBits -= 1
        threshold >>>= 1
    end while
    if bitCount > 0 then
      out.writeByte(container.toInt)

  end writeNCount

end FseCTable

/** Huffman coding of literals (RFC 8878 section 4.2) */
private[codec] object HuffmanEncoder:
  final val MaxBits = 11

  /**
    * Code lengths for the symbols `0 until numSymbols` (0 for absent ones): a Huffman code, limited
    * to `maxBits` and complete, as the format requires. Needs at least two present symbols.
    */
  def codeLengths(counts: Array[Int], numSymbols: Int, maxBits: Int): Array[Int] =
    // By count, then by symbol: sorted as packed longs, so no tuple is boxed per symbol
    var keys  = new Array[Long](numSymbols)
    var nKeys = 0
    var sym   = 0
    while sym < numSymbols do
      if counts(sym) > 0 then
        keys(nKeys) =
          (
            counts(sym).toLong << 16
          ) | sym
        nKeys += 1
      sym += 1
    keys = java.util.Arrays.copyOf(keys, nKeys)
    java.util.Arrays.sort(keys)
    val present = keys.map(k =>
      (
        k & 0xffff
      ).toInt
    )
    val n      = present.length
    val weight = new Array[Long](2 * n)
    val parent = new Array[Int](2 * n)
    var k      = 0
    while k < n do
      weight(k) = counts(present(k))
      k += 1
    // Two queues: sorted leaves, and internal nodes, which are created in increasing weight
    var leaf        = 0
    var internal    = n
    var next        = n
    def pick(): Int =
      if leaf < n && (internal >= next || weight(leaf) <= weight(internal)) then
        leaf += 1
        leaf - 1
      else
        internal += 1
        internal - 1
    while next < 2 * n - 1 do
      val a = pick()
      val b = pick()
      weight(next) = weight(a) + weight(b)
      parent(a) = next
      parent(b) = next
      next += 1
    val depth = new Array[Int](2 * n)
    k = 2 * n - 3
    while k >= 0 do
      depth(k) = depth(parent(k)) + 1
      k -= 1
    // `present` is sorted by count, so index 0 is the least frequent symbol
    val len   = Array.tabulate(n)(i => math.min(depth(i), maxBits))
    val cap   = 1L << maxBits
    var kraft = 0L
    k = 0
    while k < n do
      kraft += 1L << (maxBits - len(k))
      k += 1
    // Clamping overfills the code: lengthen the rarest symbols among the longest below the limit
    while kraft > cap do
      var best = -1
      k = 0
      while k < n do
        if len(k) < maxBits && (best < 0 || len(k) > len(best)) then
          best = k
        k += 1
      kraft -= 1L << (maxBits - len(best) - 1)
      len(best) += 1
    // Then fill any gap by shortening the most frequent symbols that fit in it
    while kraft < cap do
      val gap  = cap - kraft
      var best = -1
      k = n - 1
      while k >= 0 && best < 0 do
        if len(k) > 1 && (
            1L << (maxBits - len(k))
          ) <= gap
        then
          best = k
        k -= 1
      kraft += 1L << (maxBits - len(best))
      len(best) -= 1
    val lengths = new Array[Int](numSymbols)
    k = 0
    while k < n do
      lengths(present(k)) = len(k)
      k += 1
    lengths

  end codeLengths

  /** How often each byte value occurs in the first `n` bytes of `src` */
  def histogram(src: Array[Byte], n: Int): Array[Int] =
    // Two tables, so that a run of one byte value does not wait on its own last increment
    val c1 = new Array[Int](256)
    val c2 = new Array[Int](256)
    var i  = 0
    while i < n - 1 do
      c1(src(i) & 0xff) += 1
      c2(src(i + 1) & 0xff) += 1
      i += 2
    if i < n then
      c1(src(i) & 0xff) += 1
    i = 0
    while i < 256 do
      c1(i) += c2(i)
      i += 1
    c1

  /**
    * Code values matching the decoder's table (by weight, then by symbol) in the low 16 bits, and
    * code lengths above them
    */
  def codes(lengths: Array[Int], numSymbols: Int): Array[Int] =
    val maxLen    = lengths.max
    val rankCount = new Array[Int](maxLen + 2)
    var s         = 0
    while s < numSymbols do
      if lengths(s) > 0 then
        rankCount(maxLen + 1 - lengths(s)) += 1
      s += 1
    val rankStart = new Array[Int](maxLen + 2)
    var next      = 0
    var w         = 1
    while w <= maxLen do
      rankStart(w) = next
      next += rankCount(w) << (w - 1)
      w += 1
    val codes = new Array[Int](numSymbols)
    s = 0
    while s < numSymbols do
      if lengths(s) > 0 then
        val wt = maxLen + 1 - lengths(s)
        codes(s) =
          (
            rankStart(wt) >>> (wt - 1)
          ) | (lengths(s) << 16)
        rankStart(wt) += 1 << (wt - 1)
      s += 1
    codes

  end codes

  /**
    * Writes the tree description: the weights of symbols below `maxSym` (the last weight is
    * implied), FSE-compressed or 4 bits each, whichever is smaller. False when neither fits.
    */
  def writeTree(lengths: Array[Int], maxSym: Int, out: ByteBuf): Boolean =
    val maxLen  = lengths.max
    val count   = maxSym
    val weights =
      Array.tabulate(count) { s =>
        if lengths(s) > 0 then
          maxLen + 1 - lengths(s)
        else
          0
      }
    val fse =
      if count >= 2 then
        compressWeights(weights, count)
      else
        null
    val directSize =
      1 + (
        count + 1
      ) / 2
    if fse != null && fse.size < 128 && (count > 128 || fse.size + 1 < directSize) then
      out.writeByte(fse.size)
      out.write(fse)
      true
    else if count <= 128 then
      out.writeByte(127 + count)
      var i = 0
      while i < count do
        val hi = weights(i)
        val lo =
          if i + 1 < count then
            weights(i + 1)
          else
            0
        out.writeByte(
          (
            hi << 4
          ) | lo
        )
        i += 2
      true
    else
      false

  end writeTree

  /** FSE-compresses the weights with two interleaved states, as [[HuffmanTable.read]] decodes */
  private def compressWeights(weights: Array[Int], n: Int): ByteBuf =
    val counts = new Array[Int](MaxBits + 2)
    var max    = 0
    var i      = 0
    while i < n do
      counts(weights(i)) += 1
      max = math.max(max, weights(i))
      i += 1
    val distinct = counts.count(_ > 0)
    val log      = FseCTable.optimalLog(6, n, max, distinct)
    // No symbol above half the table: then every state reads at least one bit, which the decoder
    // relies on to find the end of the stream
    val norm = FseCTable.normalize(counts, max, n, log, 1 << (log - 1))
    val out  = ByteBuf(64)
    FseCTable.writeNCount(norm, max + 1, log, out)
    val ct = FseCTable.build(norm, max + 1, log)
    val w  = BackwardBitWriter(out)
    var ip = n
    var s1 = 0
    var s2 = 0
    if (
        n & 1
      ) != 0
    then
      s1 = ct.initState(weights(n - 1))
      s2 = ct.initState(weights(n - 2))
      s1 = ct.encode(w, s1, weights(n - 3))
      ip = n - 3
    else
      s2 = ct.initState(weights(n - 1))
      s1 = ct.initState(weights(n - 2))
      ip = n - 2
    while ip > 0 do
      s2 = ct.encode(w, s2, weights(ip - 1))
      s1 = ct.encode(w, s1, weights(ip - 2))
      ip -= 2
    ct.flush(w, s2)
    ct.flush(w, s1)
    w.close()
    out

  end compressWeights

  /** Encodes `n` literals as one stream, last literal first, so the decoder reads them in order */
  def encodeStream(src: Array[Byte], from: Int, n: Int, codes: Array[Int], out: ByteBuf): Unit =
    // At most 11 bits per literal, so five fit in the container next to the 7 bits that a flush
    // may leave. Each flush stores 8 bytes and keeps the bits of the last partial byte.
    var pos = out.reserve(
      (
        n * 11 >>> 3
      ) + 16
    )
    val buf       = out.array
    var container = 0L
    var bits      = 0
    var i         = from + n - 1

    inline def put(b: Byte): Unit =
      val c = codes(b & 0xff)
      container |= (
        c & 0xffff
      ).toLong << bits
      bits += c >>> 16

    inline def flush(): Unit =
      Word8.putLe64(buf, pos, container)
      pos += bits >>> 3
      container >>>= bits & 0x38
      bits &= 7

    while i >= from + 4 do
      put(src(i))
      put(src(i - 1))
      put(src(i - 2))
      put(src(i - 3))
      put(src(i - 4))
      flush()
      i -= 5
    while i >= from do
      put(src(i))
      i -= 1
    // The 1 bit that marks the end
    container |= 1L << bits
    bits += 1
    Word8.putLe64(buf, pos, container)
    out.truncate(
      pos + (
        (
          bits + 7
        ) >>> 3
      )
    )

  end encodeStream

end HuffmanEncoder
