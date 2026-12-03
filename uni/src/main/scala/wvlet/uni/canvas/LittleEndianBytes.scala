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
  * Little-endian values in byte arrays, one byte at a time, for the Scala.js and Native
  * [[HeapBytes]]. Callers check the ranges.
  */
private[canvas] object LittleEndianBytes:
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

end LittleEndianBytes
