package wvlet.uni.cloud.arrow.format

import wvlet.uni.cloud.arrow.ArrowException

import java.nio.charset.StandardCharsets

/**
  * A FlatBuffers table in `b[start, end)`. Every read is checked against that range, so corrupt or
  * hostile metadata throws [[ArrowException]] instead of reading out of bounds.
  */
private[arrow] final class FlatBufferTable(b: Array[Byte], start: Int, end: Int, val pos: Int):
  import FlatBufferTable.*

  check(b, start, end, pos, 4)
  private val vt = pos - int32(b, pos)
  check(b, start, end, vt, 4)
  private val vtSize = uint16(b, vt)
  check(b, start, end, vt, vtSize)

  private def off(slot: Int): Int =
    val o = 4 + 2 * slot
    if o + 2 > vtSize then
      0
    else
      uint16(b, vt + o)

  private def at(slot: Int, size: Int): Int =
    val p = pos + off(slot)
    check(b, start, end, p, size)
    p

  def has(slot: Int): Boolean = off(slot) != 0

  def byte(slot: Int, default: Int): Int =
    if !has(slot) then
      default
    else
      b(at(slot, 1)) & 0xff

  def bool(slot: Int, default: Boolean): Boolean =
    if !has(slot) then
      default
    else
      b(at(slot, 1)) != 0

  def short(slot: Int, default: Int): Int =
    if !has(slot) then
      default
    else
      int16(b, at(slot, 2))

  def int(slot: Int, default: Int): Int =
    if !has(slot) then
      default
    else
      int32(b, at(slot, 4))

  def long(slot: Int, default: Long): Long =
    if !has(slot) then
      default
    else
      int64(b, at(slot, 8))

  private def indirect(slot: Int): Int =
    val p = at(slot, 4)
    val t = p.toLong + (int32(b, p) & 0xffffffffL)
    if t >= end then
      corrupt(s"an offset points past the metadata end (${t})")
    t.toInt

  def table(slot: Int): FlatBufferTable =
    if !has(slot) then
      null
    else
      FlatBufferTable(b, start, end, indirect(slot))

  def string(slot: Int): String =
    if !has(slot) then
      null
    else
      val s = indirect(slot)
      check(b, start, end, s, 4)
      val n = int32(b, s)
      checkRange(start, end, s + 4L, n.toLong)
      String(b, s + 4, n, StandardCharsets.UTF_8)

  /** The start and element count of a vector whose elements are `elemSize` bytes */
  def vector(slot: Int, elemSize: Int): (Int, Int) =
    if !has(slot) then
      (0, 0)
    else
      val v = indirect(slot)
      check(b, start, end, v, 4)
      val n = int32(b, v)
      checkRange(start, end, v + 4L, n.toLong * elemSize)
      (v + 4, n)

  def tables(slot: Int): IndexedSeq[FlatBufferTable] =
    val (s, n) = vector(slot, 4)
    (0 until n).map { i =>
      val p = s + 4 * i
      val t = p.toLong + (int32(b, p) & 0xffffffffL)
      if t >= end then
        corrupt(s"a vector entry points past the metadata end (${t})")
      FlatBufferTable(b, start, end, t.toInt)
    }

  def readLong(p: Int): Long = int64(b, p)
  def readInt(p: Int): Int   = int32(b, p)

end FlatBufferTable

private[arrow] object FlatBufferTable:
  /** The root table of a FlatBuffer in `b[start, end)` */
  def root(b: Array[Byte], start: Int, end: Int): FlatBufferTable =
    check(b, start, end, start, 4)
    val p = start.toLong + (int32(b, start) & 0xffffffffL)
    if p >= end then
      corrupt(s"the root table offset points past the metadata end (${p})")
    FlatBufferTable(b, start, end, p.toInt)

  def corrupt(msg: String): Nothing = throw ArrowException(s"Corrupt Arrow metadata: ${msg}")

  private def check(b: Array[Byte], start: Int, end: Int, p: Int, size: Int): Unit = checkRange(
    start,
    end,
    p.toLong,
    size.toLong
  )

  private def checkRange(start: Int, end: Int, p: Long, size: Long): Unit =
    if p < start || size < 0 || p + size > end then
      corrupt(s"${size} bytes at ${p} are outside the metadata [${start}, ${end})")

  def int32(b: Array[Byte], i: Int): Int =
    (b(i) & 0xff) | ((b(i + 1) & 0xff) << 8) | ((b(i + 2) & 0xff) << 16) | ((b(i + 3) & 0xff) << 24)

  def int16(b: Array[Byte], i: Int): Int = ((b(i) & 0xff) | ((b(i + 1) & 0xff) << 8)).toShort

  def uint16(b: Array[Byte], i: Int): Int = (b(i) & 0xff) | ((b(i + 1) & 0xff) << 8)

  def int64(b: Array[Byte], i: Int): Long =
    (int32(b, i) & 0xffffffffL) | (int32(b, i + 4).toLong << 32)

end FlatBufferTable
