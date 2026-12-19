package wvlet.uni.io.codec

/**
  * A DEFLATE (RFC 1951) and gzip (RFC 1952) decoder in Scala. Browsers have no synchronous gzip
  * API, so gzip pages use this there; other platforms use the platform's zlib through
  * wvlet.uni.io.Gzip.
  */
private[uni] object Inflate:
  private def fail(msg: String): Nothing = throw CodecException.corrupt(s"gzip: ${msg}")

  private val LengthBase = Array(
    3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131,
    163, 195, 227, 258
  )

  private val LengthExtra = Array(
    0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0
  )

  private val DistBase = Array(
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049,
    3073, 4097, 6145, 8193, 12289, 16385, 24577
  )

  private val DistExtra = Array(
    0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13
  )

  private val CodeLengthOrder = Array(
    16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15
  )

  /** Canonical Huffman code: symbol counts per code length, and symbols in code order */
  private final class Huffman(val count: Array[Int], val symbol: Array[Int])

  private def huffman(lengths: Array[Int], offset: Int, n: Int): Huffman =
    val count = new Array[Int](16)
    var i     = 0
    while i < n do
      count(lengths(offset + i)) += 1
      i += 1
    // Check the code is not over-subscribed
    var left = 1
    var len  = 1
    while len <= 15 do
      left <<= 1
      left -= count(len)
      if left < 0 then
        fail("over-subscribed Huffman code")
      len += 1
    val offs = new Array[Int](16)
    len = 1
    while len < 15 do
      offs(len + 1) = offs(len) + count(len)
      len += 1
    val symbol = new Array[Int](n)
    i = 0
    while i < n do
      val l = lengths(offset + i)
      if l != 0 then
        symbol(offs(l)) = i
        offs(l) += 1
      i += 1
    count(0) = 0
    Huffman(count, symbol)

  end huffman

  private lazy val fixedLitLen: Huffman =
    val l = new Array[Int](288)
    java.util.Arrays.fill(l, 0, 144, 8)
    java.util.Arrays.fill(l, 144, 256, 9)
    java.util.Arrays.fill(l, 256, 280, 7)
    java.util.Arrays.fill(l, 280, 288, 8)
    huffman(l, 0, 288)

  private lazy val fixedDist: Huffman = huffman(Array.fill(30)(5), 0, 30)

  /** DEFLATE's largest expansion: a 258-byte match costs at least 2 bits */
  final val MaxRatio = 1032L

  /** The largest output a decoder can return */
  final val MaxOutputSize = Int.MaxValue - 8

  /** The default output cap for `length` input bytes: as much as DEFLATE can expand to */
  def maxSizeOf(length: Int): Int = math.min(length.toLong * MaxRatio + 64, MaxOutputSize).toInt

  /**
    * Decoding state. Every gzip member writes to the same output, which grows up to `maxSize`
    * bytes, so a run of tiny members costs no more than one large one.
    */
  private final class State(
      src: Array[Byte],
      var pos: Int,
      end: Int,
      var out: Array[Byte],
      maxSize: Int
  ):
    var outPos: Int = 0
    // Where the current member's output starts: back-references cannot reach before it
    var memberStart: Int = 0
    private var bitBuf   = 0
    private var bitCnt   = 0

    def startMember(at: Int): Unit =
      pos = at
      memberStart = outPos
      bitBuf = 0
      bitCnt = 0

    def bits(n: Int): Int =
      while bitCnt < n do
        if pos >= end then
          fail("input ends early")
        bitBuf |= (src(pos) & 0xff) << bitCnt
        pos += 1
        bitCnt += 8
      val v = bitBuf & ((1 << n) - 1)
      bitBuf >>>= n
      bitCnt -= n
      v

    def alignToByte(): Unit =
      bitBuf = 0
      bitCnt = 0

    def ensureOut(n: Int): Unit =
      if n > out.length - outPos then
        if n > maxSize - outPos then
          throw CodecSizeLimitException(maxSize)
        val size = math.min(math.max(out.length.toLong * 2, outPos.toLong + n), maxSize.toLong)
        out = java.util.Arrays.copyOf(out, size.toInt)

    def decode(h: Huffman): Int =
      var code  = 0
      var first = 0
      var index = 0
      var len   = 1
      while len <= 15 do
        code |= bits(1)
        val c = h.count(len)
        if code - c < first then
          return h.symbol(index + (code - first))
        index += c
        first += c
        first <<= 1
        code <<= 1
        len += 1
      fail("invalid Huffman code")

  end State

  private def inflateBlocks(s: State): Unit =
    var last = false
    while !last do
      last = s.bits(1) == 1
      s.bits(2) match
        case 0 =>
          s.alignToByte()
          val len  = s.bits(16)
          val nlen = s.bits(16)
          if (len ^ 0xffff) != nlen then
            fail("stored block length does not match its complement")
          s.ensureOut(len)
          var i = 0
          while i < len do
            s.out(s.outPos) = s.bits(8).toByte
            s.outPos += 1
            i += 1
        case 1 =>
          codes(s, fixedLitLen, fixedDist)
        case 2 =>
          val nlen  = s.bits(5) + 257
          val ndist = s.bits(5) + 1
          val ncode = s.bits(4) + 4
          if nlen > 286 || ndist > 30 then
            fail("too many length or distance codes")
          val lengths = new Array[Int](320)
          var i       = 0
          while i < ncode do
            lengths(CodeLengthOrder(i)) = s.bits(3)
            i += 1
          val lencode = huffman(lengths, 0, 19)
          i = 0
          while i < nlen + ndist do
            val sym = s.decode(lencode)
            if sym < 16 then
              lengths(i) = sym
              i += 1
            else
              var len = 0
              val rep =
                if sym == 16 then
                  if i == 0 then
                    fail("repeat with no previous length")
                  len = lengths(i - 1)
                  3 + s.bits(2)
                else if sym == 17 then
                  3 + s.bits(3)
                else
                  11 + s.bits(7)
              if i + rep > nlen + ndist then
                fail("too many code lengths")
              var k = 0
              while k < rep do
                lengths(i) = len
                i += 1
                k += 1
          if lengths(256) == 0 then
            fail("no end-of-block code")
          val litLen = huffman(lengths, 0, nlen)
          val dist   = huffman(lengths, nlen, ndist)
          codes(s, litLen, dist)
        case _ =>
          fail("invalid block type")
      end match
    end while

  end inflateBlocks

  private def codes(s: State, litLen: Huffman, dist: Huffman): Unit =
    var done = false
    while !done do
      val sym = s.decode(litLen)
      if sym < 256 then
        s.ensureOut(1)
        s.out(s.outPos) = sym.toByte
        s.outPos += 1
      else if sym == 256 then
        done = true
      else
        val li = sym - 257
        if li >= 29 then
          fail("invalid length code")
        val len = LengthBase(li) + s.bits(LengthExtra(li))
        val di  = s.decode(dist)
        if di >= 30 then
          fail("invalid distance code")
        val d = DistBase(di) + s.bits(DistExtra(di))
        if d > s.outPos - s.memberStart then
          fail("distance is too far back")
        s.ensureOut(len)
        Lz77.copyMatch(s.out, s.outPos, d, len)
        s.outPos += len

  private def newState(
      src: Array[Byte],
      offset: Int,
      length: Int,
      sizeHint: Int,
      maxSize: Int
  ): State =
    DecodeBounds.checkRange("gzip", src.length, offset, length)
    if maxSize < 0 then
      throw IllegalArgumentException(s"gzip: negative maxSize ${maxSize}")
    val cap     = math.min(maxSize, MaxOutputSize)
    val initial = DecodeBounds.initialCapacity(math.min(math.max(sizeHint, 16), cap), length)
    State(src, offset, offset + length, new Array[Byte](initial), cap)

  private def result(s: State): Array[Byte] =
    if s.outPos == s.out.length then
      s.out
    else
      java.util.Arrays.copyOf(s.out, s.outPos)

  /**
    * Decodes gzip data, including several members back to back.
    *
    * @param sizeHint
    *   the expected output size, used for the first buffer
    * @param maxSize
    *   decoding more bytes than this fails with a [[CodecSizeLimitException]]
    */
  def gunzip(src: Array[Byte], sizeHint: Int, maxSize: Int): Array[Byte] =
    val end = src.length
    val s   = newState(src, 0, end, sizeHint, maxSize)
    var pos = 0
    while pos < end do
      if end - pos < 18 then
        fail("member is truncated")
      if (src(pos) & 0xff) != 0x1f || (src(pos + 1) & 0xff) != 0x8b then
        fail("not gzip data")
      if src(pos + 2) != 8 then
        fail("unknown compression method")
      val flags = src(pos + 3) & 0xff
      var p     = pos + 10
      if (flags & 4) != 0 then
        if p + 2 > end then
          fail("extra field is truncated")
        p += 2 + ((src(p) & 0xff) | ((src(p + 1) & 0xff) << 8))
      if (flags & 8) != 0 then
        while p < end && src(p) != 0 do
          p += 1
        p += 1
      if (flags & 16) != 0 then
        while p < end && src(p) != 0 do
          p += 1
        p += 1
      if (flags & 2) != 0 then
        p += 2
      if p > end then
        fail("header is truncated")
      s.startMember(p)
      inflateBlocks(s)
      // Skip the CRC32 and size trailer
      pos = s.pos + 8
      if pos > end then
        fail("trailer is truncated")
    end while
    result(s)

  end gunzip

  /** [[gunzip]] with an output cap of the most `src` can expand to */
  def gunzip(src: Array[Byte], sizeHint: Int): Array[Byte] = gunzip(
    src,
    sizeHint,
    maxSizeOf(src.length)
  )

  /**
    * Decodes raw DEFLATE data with no gzip or zlib wrapper, as Avro's deflate codec stores it.
    * Decoding more than `maxSize` bytes fails with a [[CodecSizeLimitException]].
    */
  def inflate(
      src: Array[Byte],
      offset: Int,
      length: Int,
      sizeHint: Int,
      maxSize: Int
  ): Array[Byte] =
    val s = newState(src, offset, length, sizeHint, maxSize)
    inflateBlocks(s)
    result(s)

  def inflate(src: Array[Byte], offset: Int, length: Int, sizeHint: Int): Array[Byte] = inflate(
    src,
    offset,
    length,
    sizeHint,
    maxSizeOf(length)
  )

end Inflate
