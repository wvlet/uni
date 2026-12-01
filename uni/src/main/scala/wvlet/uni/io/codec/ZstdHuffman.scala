package wvlet.uni.io.codec

/** Decodes Huffman-coded literals (RFC 8878 section 4.2.2) */
private[codec] object ZstdHuffman:

  // A code has at most 11 bits, so a word with up to 7 bits consumed holds 5 of them
  private final val SymbolsPerLoad = 5

  /** Decodes `n` literals from the stream in `buf[start, end)` to the start of `out` */
  def decode(
      t: HuffmanTable,
      buf: Array[Byte],
      start: Int,
      end: Int,
      out: Array[Byte],
      n: Int
  ): Unit =
    val br = BackwardBitReader(buf, start, end)
    val i  =
      if end - start < 8 then
        0
      else
        decodeFast(t, buf, br, start, out, n)
    decodeRest(t, br, out, i, n)

  /**
    * Decodes `n` literals to the start of `out` from four streams, which start at `a1` to `a4` and
    * end where the next one starts, the last at `end`. Each of the first three holds `seg`
    * literals.
    */
  def decode4(
      t: HuffmanTable,
      buf: Array[Byte],
      a1: Int,
      a2: Int,
      a3: Int,
      a4: Int,
      end: Int,
      out: Array[Byte],
      seg: Int,
      n: Int
  ): Unit =
    val b1 = BackwardBitReader(buf, a1, a2)
    val b2 = BackwardBitReader(buf, a2, a3)
    val b3 = BackwardBitReader(buf, a3, a4)
    val b4 = BackwardBitReader(buf, a4, end)
    val i  =
      if a2 - a1 < 8 || a3 - a2 < 8 || a4 - a3 < 8 || end - a4 < 8 then
        0
      else
        decodeFast4(t, buf, b1, b2, b3, b4, a1, a2, a3, a4, out, seg, n - 3 * seg)
    decodeRest(t, b1, out, i, seg)
    decodeRest(t, b2, out, seg + i, 2 * seg)
    decodeRest(t, b3, out, 2 * seg + i, 3 * seg)
    decodeRest(t, b4, out, 3 * seg + i, n)

  /**
    * Decodes literals while the stream has 8 bytes left below the read position, and returns how
    * many. Each load of 8 bytes serves 5 symbols. The stream must have at least 8 bytes.
    */
  private def decodeFast(
      t: HuffmanTable,
      buf: Array[Byte],
      br: BackwardBitReader,
      start: Int,
      out: Array[Byte],
      n: Int
  ): Int =
    val entries = t.entries
    val shift   = 64 - t.maxBits
    val stop    = n - SymbolsPerLoad
    var p       = br.ptr
    var c       = br.consumed
    var i       = 0
    while i <= stop && p - (c >>> 3) >= start do
      p -= c >>> 3
      c &= 7
      var w                           = Word8.le64(buf, p) << c
      var used                        = 0
      inline def symbol(j: Int): Unit =
        val e = entries((w >>> shift).toInt)
        out(i + j) = (e >> 8).toByte
        w <<= e
        used += e
      symbol(0)
      symbol(1)
      symbol(2)
      symbol(3)
      symbol(4)
      c += used & 0xff
      i += SymbolsPerLoad
    br.moveTo(p, c)
    i

  end decodeFast

  /**
    * [[decodeFast]] for four streams at once, returning how many literals of each it decoded, up to
    * `n`. A stream's next symbol waits on the symbol before it, so a single stream leaves most of
    * the CPU idle; the other three run in that time. Kept apart from [[decode4]], so the JIT has
    * registers for the streams' state.
    *
    * An entry serves as it is for the shift, which uses only its low 6 bits, and for the sum of the
    * code lengths, which is taken from the sum's low byte.
    */
  private def decodeFast4(
      t: HuffmanTable,
      buf: Array[Byte],
      b1: BackwardBitReader,
      b2: BackwardBitReader,
      b3: BackwardBitReader,
      b4: BackwardBitReader,
      a1: Int,
      a2: Int,
      a3: Int,
      a4: Int,
      out: Array[Byte],
      seg: Int,
      n: Int
  ): Int =
    val entries = t.entries
    val shift   = 64 - t.maxBits
    val o2      = seg
    val o3      = 2 * seg
    val o4      = 3 * seg
    val stop    = n - SymbolsPerLoad
    var p1      = b1.ptr
    var p2      = b2.ptr
    var p3      = b3.ptr
    var p4      = b4.ptr
    var c1      = b1.consumed
    var c2      = b2.consumed
    var c3      = b3.consumed
    var c4      = b4.consumed
    var i       = 0
    while i <= stop &&
      // All four streams have the 8 bytes to load
      (
        (p1 - (c1 >>> 3) - a1) |
          (p2 - (c2 >>> 3) - a2) |
          (p3 - (c3 >>> 3) - a3) |
          (p4 - (c4 >>> 3) - a4)
      ) >= 0
    do
      p1 -= c1 >>> 3
      p2 -= c2 >>> 3
      p3 -= c3 >>> 3
      p4 -= c4 >>> 3
      c1 &= 7
      c2 &= 7
      c3 &= 7
      c4 &= 7
      var w1  = Word8.le64(buf, p1) << c1
      var w2  = Word8.le64(buf, p2) << c2
      var w3  = Word8.le64(buf, p3) << c3
      var w4  = Word8.le64(buf, p4) << c4
      var t1  = 0
      var t2  = 0
      var t3  = 0
      var t4  = 0
      val e10 = entries((w1 >>> shift).toInt)
      out(i) = (e10 >> 8).toByte
      w1 <<= e10
      t1 += e10
      val e20 = entries((w2 >>> shift).toInt)
      out(o2 + i) = (e20 >> 8).toByte
      w2 <<= e20
      t2 += e20
      val e30 = entries((w3 >>> shift).toInt)
      out(o3 + i) = (e30 >> 8).toByte
      w3 <<= e30
      t3 += e30
      val e40 = entries((w4 >>> shift).toInt)
      out(o4 + i) = (e40 >> 8).toByte
      w4 <<= e40
      t4 += e40
      val e11 = entries((w1 >>> shift).toInt)
      out(i + 1) = (e11 >> 8).toByte
      w1 <<= e11
      t1 += e11
      val e21 = entries((w2 >>> shift).toInt)
      out(o2 + i + 1) = (e21 >> 8).toByte
      w2 <<= e21
      t2 += e21
      val e31 = entries((w3 >>> shift).toInt)
      out(o3 + i + 1) = (e31 >> 8).toByte
      w3 <<= e31
      t3 += e31
      val e41 = entries((w4 >>> shift).toInt)
      out(o4 + i + 1) = (e41 >> 8).toByte
      w4 <<= e41
      t4 += e41
      val e12 = entries((w1 >>> shift).toInt)
      out(i + 2) = (e12 >> 8).toByte
      w1 <<= e12
      t1 += e12
      val e22 = entries((w2 >>> shift).toInt)
      out(o2 + i + 2) = (e22 >> 8).toByte
      w2 <<= e22
      t2 += e22
      val e32 = entries((w3 >>> shift).toInt)
      out(o3 + i + 2) = (e32 >> 8).toByte
      w3 <<= e32
      t3 += e32
      val e42 = entries((w4 >>> shift).toInt)
      out(o4 + i + 2) = (e42 >> 8).toByte
      w4 <<= e42
      t4 += e42
      val e13 = entries((w1 >>> shift).toInt)
      out(i + 3) = (e13 >> 8).toByte
      w1 <<= e13
      t1 += e13
      val e23 = entries((w2 >>> shift).toInt)
      out(o2 + i + 3) = (e23 >> 8).toByte
      w2 <<= e23
      t2 += e23
      val e33 = entries((w3 >>> shift).toInt)
      out(o3 + i + 3) = (e33 >> 8).toByte
      w3 <<= e33
      t3 += e33
      val e43 = entries((w4 >>> shift).toInt)
      out(o4 + i + 3) = (e43 >> 8).toByte
      w4 <<= e43
      t4 += e43
      val e14 = entries((w1 >>> shift).toInt)
      out(i + 4) = (e14 >> 8).toByte
      w1 <<= e14
      t1 += e14
      val e24 = entries((w2 >>> shift).toInt)
      out(o2 + i + 4) = (e24 >> 8).toByte
      w2 <<= e24
      t2 += e24
      val e34 = entries((w3 >>> shift).toInt)
      out(o3 + i + 4) = (e34 >> 8).toByte
      w3 <<= e34
      t3 += e34
      val e44 = entries((w4 >>> shift).toInt)
      out(o4 + i + 4) = (e44 >> 8).toByte
      w4 <<= e44
      t4 += e44
      c1 += t1 & 0xff
      c2 += t2 & 0xff
      c3 += t3 & 0xff
      c4 += t4 & 0xff
      i += SymbolsPerLoad
    end while
    b1.moveTo(p1, c1)
    b2.moveTo(p2, c2)
    b3.moveTo(p3, c3)
    b4.moveTo(p4, c4)
    i

  end decodeFast4

  /** Decodes the literals `out(from)` to `out(to - 1)`, which must be the rest of the stream */
  private def decodeRest(
      t: HuffmanTable,
      br: BackwardBitReader,
      out: Array[Byte],
      from: Int,
      to: Int
  ): Unit =
    val entries = t.entries
    val maxBits = t.maxBits
    var i       = from
    while i < to do
      val e = entries(br.peek(maxBits))
      out(i) = (e >> 8).toByte
      br.skip(e & 0xff)
      i += 1
    if br.remaining != 0 then
      Zstd.fail("Huffman stream has the wrong length")

end ZstdHuffman
