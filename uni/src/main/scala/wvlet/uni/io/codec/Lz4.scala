package wvlet.uni.io.codec

/** Decoder for the LZ4 block format, which Parquet's LZ4_RAW codec uses */
private[uni] object Lz4:

  /**
    * The most an LZ4 block can expand: each extra length byte adds 255 bytes to a match. Checked
    * before allocating, so a forged size cannot ask for gigabytes.
    */
  final val MaxRatio = 256L

  def decompress(src: Array[Byte], offset: Int, length: Int, expectedSize: Int): Array[Byte] =
    DecodeBounds.checkExpansion("LZ4", length, expectedSize, MaxRatio)
    val out = new Array[Byte](expectedSize)
    val n   = decompressInto(src, offset, length, out, 0, expectedSize)
    if n != expectedSize then
      throw CodecException.corrupt(s"LZ4: decoded ${n} bytes, expected ${expectedSize}")
    out

  /**
    * Decodes one block into `out(outOffset)` to `out(outOffset + outLimit - 1)`, leaving the bytes
    * past those as they were, and returns the number of bytes written. On the JVM, [[Lz4Loop]]
    * decodes most of the block, and the code here its last bytes and anything corrupt.
    */
  def decompressInto(
      src: Array[Byte],
      offset: Int,
      length: Int,
      out: Array[Byte],
      outOffset: Int,
      outLimit: Int
  ): Int =
    def fail(msg: String): Nothing = throw CodecException.corrupt(s"LZ4: ${msg}")
    DecodeBounds.checkRange("LZ4", src.length, offset, length)
    DecodeBounds.checkRange("LZ4", out.length, outOffset, outLimit)
    val end = offset + length
    var ip  = offset
    var op  = outOffset
    val oe  = outOffset + outLimit

    def byteAt(i: Int): Int =
      if i >= end then
        fail("input ends early")
      src(i) & 0xff

    def readLength(base: Int): Int =
      var len = base
      if base == 15 then
        var b = 255
        while b == 255 do
          b = byteAt(ip)
          ip += 1
          len += b
          if len < 0 then
            fail("length overflows")
      len

    if Lz4Loop.enabled then
      val st = Lz4Loop.run(src, ip, end, out, op, oe)
      ip = (st >>> 32).toInt
      op = st.toInt

    var done = length == 0
    while !done do
      val token = byteAt(ip)
      ip += 1
      val litLen = readLength(token >>> 4)
      if litLen > end - ip || litLen > oe - op then
        fail("literal runs past the end of the buffer")
      System.arraycopy(src, ip, out, op, litLen)
      ip += litLen
      op += litLen
      if ip == end then
        // The last sequence has literals only
        done = true
      else
        val matchOffset = byteAt(ip) | (byteAt(ip + 1) << 8)
        ip += 2
        if matchOffset == 0 || matchOffset > op - outOffset then
          fail(s"match offset ${matchOffset} is out of range")
        val matchLen = readLength(token & 0x0f) + 4
        // A length near Int.MaxValue overflows when 4 is added
        if matchLen < 0 || matchLen > oe - op then
          fail("match runs past the end of the output")
        Lz77.copyMatch(out, op, matchOffset, matchLen)
        op += matchLen
    end while
    op - outOffset

  end decompressInto

end Lz4
