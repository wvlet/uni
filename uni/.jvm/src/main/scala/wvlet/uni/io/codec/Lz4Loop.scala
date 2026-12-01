package wvlet.uni.io.codec

/**
  * The JVM's fast loop for [[Lz4]]: it decodes sequences (a literal run, then a match) and returns
  * at the first one it leaves to the caller's checked decoder, or near the end of the input or the
  * output.
  *
  * The 8 bytes at a sequence hold its token, up to 4 literal bytes, the 2-byte match offset, and
  * the token of the next sequence. The loop carries that next token over, so the next position
  * comes from the carried token and doesn't wait on a load at an address that depends on this
  * sequence. Loading each token from memory instead made that wait the limit, about 11 cycles per
  * sequence. Runs of 5 to 14 literals, which are rare in columnar data, take that slower load.
  */
private[uni] object Lz4Loop:
  /** Tells the shared decoder that this platform has the loop */
  inline val enabled = true

  /** Input bytes the loop reads from a sequence's first byte: 4 bytes after 14 literals */
  private inline val InputMargin = 19

  /** Output bytes the loop may write from a sequence's first: 14 literals, then a 24-byte move */
  private inline val OutputMargin = 38

  /** The input and output positions as one value: ip in the high 32 bits, op in the low 32 */
  private inline def state(ip: Int, op: Int): Long = (ip.toLong << 32) | op

  /**
    * Decodes sequences from `src(start)` on, writing from `out(outStart)` on and never at or past
    * `out(limit)`. Returns the new input position in the high 32 bits and the new output position
    * in the low 32. It stops, having consumed whole sequences only, at a sequence it doesn't decode
    * (the last one of a block, or a corrupt one), or near `end` or `limit`.
    */
  def run(
      src: Array[Byte],
      start: Int,
      end: Int,
      out: Array[Byte],
      outStart: Int,
      limit: Int
  ): Long =
    val ipLimit = end - InputMargin
    val opLimit = limit - OutputMargin
    var ip      = start
    var op      = outStart
    if ip > ipLimit then
      return state(ip, op)
    // Always the byte at src(ip)
    var token = src(ip) & 0xff
    while ip <= ipLimit && op <= opLimit do
      val litLen   = token >>> 4
      val matchLen = (token & 15) + 4
      // The bytes after the literals: the match offset, then the next token
      val rest =
        if litLen <= 4 then
          (Word8.le64(src, ip) >>> (8 + (litLen << 3))).toInt
        else if litLen < 15 then
          Word8.le32(src, ip + 1 + litLen)
        else
          0
      val offset = rest & 0xffff
      // Separate branches: C2's code for one combined test ran slower, by 1.5x on some pages
      if matchLen > 18 || offset < 8 || offset > op + litLen - outStart then
        val st = rareSequence(src, ip, end, out, op, outStart, limit)
        if st < 0 then
          return state(ip, op)
        ip = (st >>> 32).toInt
        op = st.toInt
        if ip > ipLimit then
          return state(ip, op)
        token = src(ip) & 0xff
      else
        // Each move may write past the bytes it is for; later moves overwrite those
        Word8.copy(src, ip + 1, out, op)
        if litLen > 8 then
          Word8.copy(src, ip + 9, out, op + 8)
        ip = (ip + 3) + litLen
        op += litLen
        token = (rest >>> 16) & 0xff
        val from = op - offset
        Word8.copy(out, from, out, op)
        Word8.copy(out, from + 8, out, op + 8)
        Word8.copy(out, from + 16, out, op + 16)
        op += matchLen
    end while
    state(ip, op)

  end run

  /**
    * Decodes the sequence at `src(start)`, one the loop's body doesn't take, when it is valid, has
    * a match, and fits in the input and the output. Returns the new positions, or -1 for any other
    * sequence, which the caller's checked decoder then decodes or rejects.
    *
    * It must stay out of [[run]]: where C2 inlined it, the loop ran up to 1.8x slower, and whether
    * it did varied from one JVM to the next. C2 never inlines a method of more than 325 bytecodes
    * (FreqInlineSize), so the length loops and the common match copy are written into this method.
    */
  private def rareSequence(
      src: Array[Byte],
      start: Int,
      end: Int,
      out: Array[Byte],
      outPos: Int,
      outStart: Int,
      limit: Int
  ): Long =
    val token  = src(start) & 0xff
    var ip     = start + 1
    var op     = outPos
    var litLen = token >>> 4
    if litLen == 15 then
      var b = 255
      while b == 255 do
        if ip >= end then
          return -1
        b = src(ip) & 0xff
        ip += 1
        litLen += b
        if litLen < 0 then
          return -1
    // The 2 bytes after the literals are the match offset
    if litLen > end - ip - 2 || litLen > limit - op then
      return -1
    WideCopy.literal(src, ip, out, op, litLen, limit)
    ip += litLen
    op += litLen
    val offset = (src(ip) & 0xff) | ((src(ip + 1) & 0xff) << 8)
    ip += 2
    if offset == 0 || offset > op - outStart then
      return -1
    var matchLen = token & 15
    if matchLen == 15 then
      var b = 255
      while b == 255 do
        if ip >= end then
          return -1
        b = src(ip) & 0xff
        ip += 1
        matchLen += b
        if matchLen < 0 then
          return -1
    matchLen += 4
    if matchLen < 0 || matchLen > limit - op then
      return -1
    if offset < 32 || matchLen > limit - op - 32 then
      copyCloseMatch(out, op, offset, matchLen, limit)
    else if matchLen >= 512 && offset >= matchLen then
      System.arraycopy(out, op - offset, out, op, matchLen)
    else
      // 32 bytes at a time, the last move going past the match: most matches end after one or two
      val from = op - offset
      var i    = 0
      while i < matchLen do
        Word8.copy(out, from + i, out, op + i)
        Word8.copy(out, from + i + 8, out, op + i + 8)
        Word8.copy(out, from + i + 16, out, op + i + 16)
        Word8.copy(out, from + i + 24, out, op + i + 24)
        i += 32
    state(ip, op + matchLen)

  end rareSequence

  /**
    * Copies `len` bytes from `op - offset` to `op`, writing nothing at or past `limit`, for an
    * offset below 32 or a match that ends close to `limit`
    */
  private def copyCloseMatch(out: Array[Byte], op: Int, offset: Int, len: Int, limit: Int): Unit =
    var i        = 0
    var distance = offset
    if offset < 8 then
      // A repeating pattern also repeats at any multiple of its offset. After these 8 bytes, the
      // smallest multiple of at least 8 is a valid distance too
      val n = math.min(len, 8)
      while i < n do
        out(op + i) = out(op + i - offset)
        i += 1
      distance = PatternDistance(offset)
    // Moves of 8 bytes, the last one past the match when that fits, as later moves overwrite it
    val wide =
      if len <= limit - op - 8 then
        len
      else
        len - 7
    while i < wide do
      Word8.copy(out, op + i - distance, out, op + i)
      i += 8
    while i < len do
      out(op + i) = out(op + i - distance)
      i += 1

  end copyCloseMatch

  /** The smallest multiple of each offset below 8 that is at least 8 */
  private val PatternDistance: Array[Int] = Array(0, 8, 8, 9, 8, 10, 12, 14)

end Lz4Loop
