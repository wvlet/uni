package wvlet.uni.io.codec

/**
  * Reads a bitstream backward, from its last bit toward its first, as ZSTD's FSE and Huffman
  * streams require. The last byte holds a 1 marking where the data starts.
  */
private[codec] final class BackwardBitReader(buf: Array[Byte], start: Int, end: Int):
  // As in zstd's BIT_DStream: `container` holds the 8 stream bytes at [ptr, ptr + 8) as a
  // little-endian word, and reads take bits from its top down; `consumed` counts the bits already
  // taken. `ptr` may go below `start`: the bytes there read as zeros, as the format requires.
  // Not private: ZstdHuffman keeps these in locals in its hot loops
  private[codec] var ptr: Int        = 0
  private[codec] var container: Long = 0L
  private[codec] var consumed: Int   = 0

  locally {
    val bitCount = BackwardBitReader.bitCount(buf, start, end)
    val length   = end - start
    if length >= 8 then
      ptr = end - 8
      container = Word8.le64(buf, ptr)
    else
      // Place the short stream at the top of the word; the missing low bytes are zeros
      var v = 0L
      var i = 0
      while i < length do
        v |= (buf(start + i) & 0xffL) << (8 * i)
        i += 1
      ptr = end - 8
      container = v << (8 * (8 - length))
    // Skip the zero padding above the end marker, and the marker itself
    consumed = length * 8 - bitCount
  }

  /** Continues with `n` bits consumed from the 8 bytes at `p`, which must be inside the stream */
  private[codec] def moveTo(p: Int, n: Int): Unit =
    ptr = p
    consumed = n
    container = Word8.le64(buf, p)

  /** Bits not yet read; negative after reading past the start (the missing bits are zeros) */
  def remaining: Long = (ptr - start).toLong * 8 + 64 - consumed

  /** Moves the window down until `n` more bits fit in it */
  private[codec] def refill(n: Int): Unit =
    while consumed + n > 64 do
      val bytes = consumed >>> 3
      if ptr - bytes >= start then
        ptr -= bytes
        consumed &= 7
        container = Word8.le64(buf, ptr)
      else if ptr > start then
        // Only part of a step is left before the start: load the first 8 bytes
        consumed -= (ptr - start) * 8
        ptr = start
        container = Word8.le64(buf, ptr)
      else
        // Below the start: shift in zero bytes
        container =
          if bytes >= 8 then
            0L
          else
            container << (8 * bytes)
        ptr -= bytes
        consumed &= 7

  /** The next `n` bits (n <= 32) without consuming them */
  def peek(n: Int): Int =
    if consumed + n > 64 then
      refill(n)
    // The extra 1-bit shift makes n = 0 return 0
    ((container << consumed) >>> 1 >>> (63 - n)).toInt

  def read(n: Int): Int =
    val v = peek(n)
    consumed += n
    v

  def skip(n: Int): Unit = consumed += n

  def isOverflowed: Boolean = remaining < 0

end BackwardBitReader

private[codec] object BackwardBitReader:
  /** The number of data bits in `buf[start, end)`, below the end marker */
  def bitCount(buf: Array[Byte], start: Int, end: Int): Int =
    if end <= start then
      Zstd.fail("bitstream is empty")
    val last = buf(end - 1) & 0xff
    if last == 0 then
      Zstd.fail("bitstream has no end marker")
    (end - start - 1) * 8 + Zstd.highBit(last)

  /**
    * The `n` (<= 32) bits above bit `pos` of the stream starting at `buf(start)`, byte by byte. The
    * bits below the start, where `pos` is negative, read as zeros.
    */
  def bitsAt(buf: Array[Byte], start: Int, pos: Int, n: Int): Int =
    if pos + n <= 0 then
      0
    else
      var v   = 0L
      var i   = (pos + n - 1) >> 3
      val low = pos >> 3
      while i >= low do
        v <<= 8
        if i >= 0 then
          v |= buf(start + i) & 0xffL
        i -= 1
      ((v >>> (pos & 7)) & ~(-1L << n)).toInt

end BackwardBitReader

/** A forward bit reader for FSE table descriptions. The bits past the end read as zeros */
private[codec] final class ForwardBitReader(buf: Array[Byte], start: Int, end: Int):
  private var bitPos: Int = 0

  /** The next `n` (<= 16) bits without consuming them */
  def peek(n: Int): Int =
    val at   = start + (bitPos >>> 3)
    val word =
      if at <= end - 4 then
        Word8.le32(buf, at)
      else
        var v = 0
        var i = at
        while i < end do
          v |= (buf(i) & 0xff) << (8 * (i - at))
          i += 1
        v
    (word >>> (bitPos & 7)) & ((1 << n) - 1)

  def skip(n: Int): Unit = bitPos += n

  def read(n: Int): Int =
    val v = peek(n)
    skip(n)
    v

  def bytesUsed: Int = (bitPos + 7) >>> 3
