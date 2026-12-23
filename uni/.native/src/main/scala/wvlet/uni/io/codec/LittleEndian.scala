package wvlet.uni.io.codec

import scala.scalanative.libc.string.memcpy
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/**
  * Bulk reads and writes of little-endian values in byte arrays, for PLAIN Parquet pages, Arrow
  * buffers, and heap canvases. Scala Native targets are little-endian, so same-width copies are one
  * `memcpy`. Callers check the ranges.
  */
private[uni] object LittleEndian:
  def shorts(src: Array[Byte], off: Int, dst: Array[Short], dstOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(dstOff), src.atUnsafe(off), (n * 2).toCSize)

  def ints(src: Array[Byte], off: Int, dst: Array[Int], dstOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(dstOff), src.atUnsafe(off), (n * 4).toCSize)

  def intsAsLongs(src: Array[Byte], off: Int, dst: Array[Long], dstOff: Int, n: Int): Unit =
    var i = 0
    while i < n do
      dst(dstOff + i) = Word8.le32(src, off + i * 4).toLong
      i += 1

  def longs(src: Array[Byte], off: Int, dst: Array[Long], dstOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(dstOff), src.atUnsafe(off), (n * 8).toCSize)

  def floats(src: Array[Byte], off: Int, dst: Array[Float], dstOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(dstOff), src.atUnsafe(off), (n * 4).toCSize)

  def doubles(src: Array[Byte], off: Int, dst: Array[Double], dstOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(dstOff), src.atUnsafe(off), (n * 8).toCSize)

  def putShorts(dst: Array[Byte], off: Int, src: Array[Short], srcOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(off), src.atUnsafe(srcOff), (n * 2).toCSize)

  def putInts(dst: Array[Byte], off: Int, src: Array[Int], srcOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(off), src.atUnsafe(srcOff), (n * 4).toCSize)

  def putLongs(dst: Array[Byte], off: Int, src: Array[Long], srcOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(off), src.atUnsafe(srcOff), (n * 8).toCSize)

  def putFloats(dst: Array[Byte], off: Int, src: Array[Float], srcOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(off), src.atUnsafe(srcOff), (n * 4).toCSize)

  def putDoubles(dst: Array[Byte], off: Int, src: Array[Double], srcOff: Int, n: Int): Unit =
    if n > 0 then
      memcpy(dst.atUnsafe(off), src.atUnsafe(srcOff), (n * 8).toCSize)

end LittleEndian
