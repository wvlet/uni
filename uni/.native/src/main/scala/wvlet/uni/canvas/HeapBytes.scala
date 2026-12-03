/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.canvas

import java.nio.ByteOrder
import scala.scalanative.libc.string.memcpy
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/**
  * Little-endian access to byte arrays for [[HeapCanvas]]. Values are assembled one byte at a time;
  * bulk copies use `memcpy` on little-endian machines. Callers check the ranges.
  */
private[canvas] object HeapBytes:
  private val isLittleEndian = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN

  inline def getShort(b: Array[Byte], i: Int): Short = (u(b, i) | (u(b, i + 1) << 8)).toShort

  inline def getInt(b: Array[Byte], i: Int): Int =
    u(b, i) | (u(b, i + 1) << 8) | (u(b, i + 2) << 16) | (u(b, i + 3) << 24)

  inline def getLong(b: Array[Byte], i: Int): Long =
    (getInt(b, i + 4).toLong << 32) | (getInt(b, i).toLong & 0xffffffffL)

  inline def putShort(b: Array[Byte], i: Int, v: Short): Unit =
    b(i) = v.toByte
    b(i + 1) = (v >> 8).toByte

  inline def putInt(b: Array[Byte], i: Int, v: Int): Unit =
    b(i) = v.toByte
    b(i + 1) = (v >> 8).toByte
    b(i + 2) = (v >> 16).toByte
    b(i + 3) = (v >> 24).toByte

  inline def putLong(b: Array[Byte], i: Int, v: Long): Unit =
    putInt(b, i, v.toInt)
    putInt(b, i + 4, (v >>> 32).toInt)

  private inline def u(b: Array[Byte], i: Int): Int = b(i) & 0xff

  def getShorts(b: Array[Byte], i: Int, dst: Array[Short], dstOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(dst.atUnsafe(dstOff), b.atUnsafe(i), (n * 2).toCSize)
    else
      var k = 0
      while k < n do
        dst(dstOff + k) = getShort(b, i + k * 2)
        k += 1

  def getInts(b: Array[Byte], i: Int, dst: Array[Int], dstOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(dst.atUnsafe(dstOff), b.atUnsafe(i), (n * 4).toCSize)
    else
      var k = 0
      while k < n do
        dst(dstOff + k) = getInt(b, i + k * 4)
        k += 1

  def getLongs(b: Array[Byte], i: Int, dst: Array[Long], dstOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(dst.atUnsafe(dstOff), b.atUnsafe(i), (n * 8).toCSize)
    else
      var k = 0
      while k < n do
        dst(dstOff + k) = getLong(b, i + k * 8)
        k += 1

  def getFloats(b: Array[Byte], i: Int, dst: Array[Float], dstOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(dst.atUnsafe(dstOff), b.atUnsafe(i), (n * 4).toCSize)
    else
      var k = 0
      while k < n do
        dst(dstOff + k) = java.lang.Float.intBitsToFloat(getInt(b, i + k * 4))
        k += 1

  def getDoubles(b: Array[Byte], i: Int, dst: Array[Double], dstOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(dst.atUnsafe(dstOff), b.atUnsafe(i), (n * 8).toCSize)
    else
      var k = 0
      while k < n do
        dst(dstOff + k) = java.lang.Double.longBitsToDouble(getLong(b, i + k * 8))
        k += 1

  def putShorts(b: Array[Byte], i: Int, src: Array[Short], srcOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(b.atUnsafe(i), src.atUnsafe(srcOff), (n * 2).toCSize)
    else
      var k = 0
      while k < n do
        putShort(b, i + k * 2, src(srcOff + k))
        k += 1

  def putInts(b: Array[Byte], i: Int, src: Array[Int], srcOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(b.atUnsafe(i), src.atUnsafe(srcOff), (n * 4).toCSize)
    else
      var k = 0
      while k < n do
        putInt(b, i + k * 4, src(srcOff + k))
        k += 1

  def putLongs(b: Array[Byte], i: Int, src: Array[Long], srcOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(b.atUnsafe(i), src.atUnsafe(srcOff), (n * 8).toCSize)
    else
      var k = 0
      while k < n do
        putLong(b, i + k * 8, src(srcOff + k))
        k += 1

  def putFloats(b: Array[Byte], i: Int, src: Array[Float], srcOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(b.atUnsafe(i), src.atUnsafe(srcOff), (n * 4).toCSize)
    else
      var k = 0
      while k < n do
        putInt(b, i + k * 4, java.lang.Float.floatToRawIntBits(src(srcOff + k)))
        k += 1

  def putDoubles(b: Array[Byte], i: Int, src: Array[Double], srcOff: Int, n: Int): Unit =
    if isLittleEndian then
      if n > 0 then
        memcpy(b.atUnsafe(i), src.atUnsafe(srcOff), (n * 8).toCSize)
    else
      var k = 0
      while k < n do
        putLong(b, i + k * 8, java.lang.Double.doubleToRawLongBits(src(srcOff + k)))
        k += 1

end HeapBytes
