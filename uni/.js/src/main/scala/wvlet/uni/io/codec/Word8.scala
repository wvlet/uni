package wvlet.uni.io.codec

/** 8-byte reads from byte arrays; the JVM and Scala Native versions also copy 8-byte words */
private[uni] object Word8:

  /** Writes `v` in little-endian order to `b(i)` to `b(i + 7)`, which must be inside the array */
  inline def putLe64(b: Array[Byte], i: Int, v: Long): Unit =
    putLe32(b, i, v.toInt)
    putLe32(b, i + 4, (v >>> 32).toInt)

  private def putLe32(b: Array[Byte], i: Int, v: Int): Unit =
    b(i) = v.toByte
    b(i + 1) = (v >>> 8).toByte
    b(i + 2) = (v >>> 16).toByte
    b(i + 3) = (v >>> 24).toByte

  /** The little-endian long at `b(i)` */
  inline def le64(b: Array[Byte], i: Int): Long =
    (Zstd.le32(b, i) & 0xffffffffL) | (Zstd.le32(b, i + 4).toLong << 32)

  /** The little-endian int at `b(i)`, where `b(i)` to `b(i + 3)` must be inside the array */
  inline def le32(b: Array[Byte], i: Int): Int = Zstd.le32(b, i)

  /**
    * The length of the match at `src(a)` and `src(b)` (`a` below `b`), whose first 4 bytes are
    * equal, counting up to `limit` (exclusive) for `b`, in the low 32 bits; the int at the end of
    * the match on the `b` side in the high 32 bits, unless fewer than 8 bytes remain there before
    * `limit`. The JVM and Scala Native versions need `b + 16 <= limit`.
    *
    * Compares 4 bytes at a time and reads the word after the match, since a `Long` is emulated on
    * Scala.js; the JVM and Scala Native versions get the word from their 8-byte loads.
    */
  def matchAndNextWord(src: Array[Byte], a: Int, b: Int, limit: Int): Long =
    val n    = 4 + matchLength(src, a + 4, b + 4, limit)
    val next =
      if b + n + 8 <= limit then
        Zstd.le32(src, b + n)
      else
        0
    n | (next.toLong << 32)

  /**
    * The number of equal bytes at `src(a)` and `src(b)`, counting up to `limit` (exclusive) for
    * `b`, where `a` is below `b`. Compares 4 bytes at a time, since a `Long` is emulated on
    * Scala.js: the first differing byte is the lowest set byte of the XOR.
    */
  def matchLength(src: Array[Byte], a: Int, b: Int, limit: Int): Int =
    var n = 0
    while b + n <= limit - 4 do
      val x = Zstd.le32(src, a + n) ^ Zstd.le32(src, b + n)
      if x != 0 then
        return n + (Integer.numberOfTrailingZeros(x) >>> 3)
      n += 4
    while b + n < limit && src(a + n) == src(b + n) do
      n += 1
    n

end Word8
