package wvlet.uni.io.codec

/** The XXH64 hash with seed 0, whose low 32 bits are the checksum of a ZSTD frame */
private[codec] object XXHash64:
  private final val P1 = 0x9e3779b185ebca87L
  private final val P2 = 0xc2b2ae3d27d4eb4fL
  private final val P3 = 0x165667b19e3779f9L
  private final val P4 = 0x85ebca77c2b2ae63L
  private final val P5 = 0x27d4eb2f165667c5L

  private inline def rotl(v: Long, n: Int): Long = (v << n) | (v >>> (64 - n))

  private inline def round(acc: Long, v: Long): Long = rotl(acc + v * P2, 31) * P1

  private inline def merge(h: Long, acc: Long): Long = (h ^ round(0L, acc)) * P1 + P4

  def hash(b: Array[Byte], offset: Int, length: Int): Long =
    val end = offset + length
    var i   = offset
    var h   = P5
    if length >= 32 then
      var v1 = P1 + P2
      var v2 = P2
      var v3 = 0L
      var v4 = -P1
      while end - i >= 32 do
        v1 = round(v1, Word8.le64(b, i))
        v2 = round(v2, Word8.le64(b, i + 8))
        v3 = round(v3, Word8.le64(b, i + 16))
        v4 = round(v4, Word8.le64(b, i + 24))
        i += 32
      h = rotl(v1, 1) + rotl(v2, 7) + rotl(v3, 12) + rotl(v4, 18)
      h = merge(h, v1)
      h = merge(h, v2)
      h = merge(h, v3)
      h = merge(h, v4)
    h += length
    while end - i >= 8 do
      h = rotl(h ^ round(0L, Word8.le64(b, i)), 27) * P1 + P4
      i += 8
    if end - i >= 4 then
      h = rotl(h ^ ((Word8.le32(b, i) & 0xffffffffL) * P1), 23) * P2 + P3
      i += 4
    while i < end do
      h = rotl(h ^ ((b(i) & 0xffL) * P5), 11) * P1
      i += 1
    h = (h ^ (h >>> 33)) * P2
    h = (h ^ (h >>> 29)) * P3
    h ^ (h >>> 32)

  end hash

end XXHash64
