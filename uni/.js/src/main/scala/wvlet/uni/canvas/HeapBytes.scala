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

/**
  * Little-endian access to byte arrays for [[HeapCanvas]], one byte at a time (the JVM version
  * reads whole values through VarHandles). Callers check the ranges.
  */
private[canvas] object HeapBytes:
  export LittleEndianBytes.{getShort, getInt, getLong, putShort, putInt, putLong}

  def getShorts(b: Array[Byte], i: Int, dst: Array[Short], dstOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      dst(dstOff + k) = getShort(b, i + k * 2)
      k += 1

  def getInts(b: Array[Byte], i: Int, dst: Array[Int], dstOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      dst(dstOff + k) = getInt(b, i + k * 4)
      k += 1

  def getLongs(b: Array[Byte], i: Int, dst: Array[Long], dstOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      dst(dstOff + k) = getLong(b, i + k * 8)
      k += 1

  def getFloats(b: Array[Byte], i: Int, dst: Array[Float], dstOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      dst(dstOff + k) = java.lang.Float.intBitsToFloat(getInt(b, i + k * 4))
      k += 1

  def getDoubles(b: Array[Byte], i: Int, dst: Array[Double], dstOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      dst(dstOff + k) = java.lang.Double.longBitsToDouble(getLong(b, i + k * 8))
      k += 1

  def putShorts(b: Array[Byte], i: Int, src: Array[Short], srcOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      putShort(b, i + k * 2, src(srcOff + k))
      k += 1

  def putInts(b: Array[Byte], i: Int, src: Array[Int], srcOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      putInt(b, i + k * 4, src(srcOff + k))
      k += 1

  def putLongs(b: Array[Byte], i: Int, src: Array[Long], srcOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      putLong(b, i + k * 8, src(srcOff + k))
      k += 1

  def putFloats(b: Array[Byte], i: Int, src: Array[Float], srcOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      putInt(b, i + k * 4, java.lang.Float.floatToRawIntBits(src(srcOff + k)))
      k += 1

  def putDoubles(b: Array[Byte], i: Int, src: Array[Double], srcOff: Int, n: Int): Unit =
    var k = 0
    while k < n do
      putLong(b, i + k * 8, java.lang.Double.doubleToRawLongBits(src(srcOff + k)))
      k += 1

end HeapBytes
