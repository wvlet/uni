package wvlet.uni.io.codec

/**
  * Bulk reads and writes of little-endian values in byte arrays, for Parquet pages and Arrow
  * buffers
  */
private[uni] object LittleEndian:
  def ints(src: Array[Byte], off: Int, dst: Array[Int], dstOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      dst(dstOff + i) = Zstd.le32(src, off + i * 4)
      i += 1

  def intsAsLongs(src: Array[Byte], off: Int, dst: Array[Long], dstOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      dst(dstOff + i) = Zstd.le32(src, off + i * 4).toLong
      i += 1

  def longs(src: Array[Byte], off: Int, dst: Array[Long], dstOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      dst(dstOff + i) = Word8.le64(src, off + i * 8)
      i += 1

  def floats(src: Array[Byte], off: Int, dst: Array[Float], dstOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      dst(dstOff + i) = java.lang.Float.intBitsToFloat(Zstd.le32(src, off + i * 4))
      i += 1

  def doubles(src: Array[Byte], off: Int, dst: Array[Double], dstOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      dst(dstOff + i) = java.lang.Double.longBitsToDouble(Word8.le64(src, off + i * 8))
      i += 1

  def putInts(dst: Array[Byte], off: Int, src: Array[Int], srcOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      Bytes.putIntLE(dst, off + i * 4, src(srcOff + i))
      i += 1

  def putLongs(dst: Array[Byte], off: Int, src: Array[Long], srcOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      Bytes.putLongLE(dst, off + i * 8, src(srcOff + i))
      i += 1

  def putFloats(dst: Array[Byte], off: Int, src: Array[Float], srcOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      Bytes.putIntLE(dst, off + i * 4, java.lang.Float.floatToRawIntBits(src(srcOff + i)))
      i += 1

  def putDoubles(dst: Array[Byte], off: Int, src: Array[Double], srcOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      Bytes.putLongLE(dst, off + i * 8, java.lang.Double.doubleToRawLongBits(src(srcOff + i)))
      i += 1

end LittleEndian
