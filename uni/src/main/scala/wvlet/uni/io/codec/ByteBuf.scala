package wvlet.uni.io.codec

/** A growable byte buffer that writes little-endian numbers and varints */
private[uni] final class ByteBuf(initialCapacity: Int = 256):
  private var buf: Array[Byte] = new Array[Byte](math.max(16, initialCapacity))
  private var len: Int         = 0

  def size: Int        = len
  def isEmpty: Boolean = len == 0
  def reset(): Unit    = len = 0

  /** The backing array; only the first `size` bytes are valid */
  def array: Array[Byte] = buf

  def toByteArray: Array[Byte] = java.util.Arrays.copyOf(buf, len)

  private def ensure(extra: Int): Unit =
    val need = len + extra
    if need < 0 then
      throw CodecException("a buffer grew beyond 2 GiB")
    if need > buf.length then
      var cap = buf.length
      while cap < need do
        cap =
          if cap > (Int.MaxValue >> 1) then
            Int.MaxValue
          else
            cap << 1
      buf = java.util.Arrays.copyOf(buf, cap)

  def writeByte(b: Int): Unit =
    ensure(1)
    buf(len) = b.toByte
    len += 1

  def write(src: Array[Byte]): Unit = write(src, 0, src.length)

  def write(src: Array[Byte], off: Int, n: Int): Unit =
    ensure(n)
    if n >= 0 && n <= ByteBuf.ShortCopy && off >= 0 && off + n <= src.length then
      // On Scala.js, System.arraycopy of bytes makes a typed-array view per call, which costs more
      // than a loop for a short run (a string value, mostly)
      var i = 0
      while i < n do
        buf(len + i) = src(off + i)
        i += 1
    else
      System.arraycopy(src, off, buf, len, n)
    len += n

  def write(other: ByteBuf): Unit = write(other.buf, 0, other.len)

  def writeIntLE(v: Int): Unit =
    ensure(4)
    buf(len) = v.toByte
    buf(len + 1) = (v >>> 8).toByte
    buf(len + 2) = (v >>> 16).toByte
    buf(len + 3) = (v >>> 24).toByte
    len += 4

  def writeLongLE(v: Long): Unit =
    ensure(8)
    var i = 0
    while i < 8 do
      buf(len + i) = (v >>> (8 * i)).toByte
      i += 1
    len += 8

  /**
    * Appends `n` bytes for the caller to fill through [[array]], and returns where they start. They
    * hold stale bytes until written, so the caller writes every one of them.
    */
  def reserve(n: Int): Int =
    if n < 0 then
      throw IllegalArgumentException(s"a negative length: ${n}")
    ensure(n)
    val start = len
    len += n
    start

  /** Keeps the first `n` bytes, to give back reserved ones that weren't needed */
  def truncate(n: Int): Unit =
    if n < 0 || n > len then
      throw IllegalArgumentException(s"truncating ${len} bytes to ${n}")
    len = n

  // Bulk little-endian writes of src(off) to src(off + n - 1), with one capacity check

  def writeIntsLE(src: Array[Int], off: Int, n: Int): Unit = setIntsLE(
    reserve(grow(srcBytes(src.length, off, n, 4))),
    src,
    off,
    n
  )

  def writeLongsLE(src: Array[Long], off: Int, n: Int): Unit = setLongsLE(
    reserve(grow(srcBytes(src.length, off, n, 8))),
    src,
    off,
    n
  )

  def writeFloatsLE(src: Array[Float], off: Int, n: Int): Unit =
    val pos = reserve(grow(srcBytes(src.length, off, n, 4)))
    LittleEndian.putFloats(buf, pos, src, off, n)

  def writeDoublesLE(src: Array[Double], off: Int, n: Int): Unit =
    val pos = reserve(grow(srcBytes(src.length, off, n, 8)))
    LittleEndian.putDoubles(buf, pos, src, off, n)

  /** Overwrites bytes from `pos`, inside [[size]], with src(off) to src(off + n - 1) */
  def setIntsLE(pos: Int, src: Array[Int], off: Int, n: Int): Unit =
    checkSet(pos, srcBytes(src.length, off, n, 4))
    LittleEndian.putInts(buf, pos, src, off, n)

  def setLongsLE(pos: Int, src: Array[Long], off: Int, n: Int): Unit =
    checkSet(pos, srcBytes(src.length, off, n, 8))
    LittleEndian.putLongs(buf, pos, src, off, n)

  // Scala Native's copies don't check bounds, so every platform checks them here

  /** The byte length of n values of `width` bytes at src(off), which must be inside src */
  private def srcBytes(srcLength: Int, off: Int, n: Int, width: Int): Long =
    if n < 0 || off < 0 || off.toLong + n > srcLength then
      throw IndexOutOfBoundsException(s"writing ${n} values at ${off} of ${srcLength}")
    n.toLong * width

  private def grow(bytes: Long): Int =
    if len + bytes > Int.MaxValue then
      throw CodecException("a buffer grew beyond 2 GiB")
    bytes.toInt

  private def checkSet(pos: Int, bytes: Long): Unit =
    if pos < 0 || pos + bytes > len then
      throw IndexOutOfBoundsException(s"setting ${bytes} bytes at ${pos} of ${len}")

  def writeUnsignedVarInt(v: Int): Unit =
    var x = v
    while (x & ~0x7f) != 0 do
      writeByte((x & 0x7f) | 0x80)
      x >>>= 7
    writeByte(x)

  def writeUnsignedVarLong(v: Long): Unit =
    var x = v
    while (x & ~0x7fL) != 0L do
      writeByte(((x & 0x7f) | 0x80).toInt)
      x >>>= 7
    writeByte(x.toInt)

  /** Overwrites 4 bytes at `pos` with `v` in little-endian order */
  def setIntLE(pos: Int, v: Int): Unit =
    buf(pos) = v.toByte
    buf(pos + 1) = (v >>> 8).toByte
    buf(pos + 2) = (v >>> 16).toByte
    buf(pos + 3) = (v >>> 24).toByte

end ByteBuf

private[uni] object ByteBuf:
  /** Copies up to this many bytes take a loop rather than System.arraycopy */
  final val ShortCopy = 32
