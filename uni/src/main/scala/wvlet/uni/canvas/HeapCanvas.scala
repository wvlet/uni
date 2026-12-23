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

import wvlet.uni.io.codec.LittleEndian

/**
  * A canvas over `size` bytes of a heap byte array starting at `base`. Values are encoded in
  * little-endian byte order through the platform's [[HeapBytes]] and `LittleEndian`.
  */
final class HeapCanvas private[canvas] (
    private[canvas] val array: Array[Byte],
    private[canvas] val base: Int,
    sizeInBytes: Int
) extends Canvas:
  override def size: Long         = sizeInBytes.toLong
  override def isOffHeap: Boolean = false

  /**
    * The array index of the given canvas offset
    */
  private[canvas] inline def arrayIndex(offset: Long): Int = base + offset.toInt

  private inline def at(offset: Long, length: Int): Int =
    checkRange(offset, length)
    arrayIndex(offset)

  override def readByte(offset: Long): Byte   = array(at(offset, 1))
  override def readShort(offset: Long): Short = HeapBytes.getShort(array, at(offset, 2))
  override def readInt(offset: Long): Int     = HeapBytes.getInt(array, at(offset, 4))
  override def readLong(offset: Long): Long   = HeapBytes.getLong(array, at(offset, 8))

  override def readBytes(offset: Long, dest: Array[Byte], destOffset: Int, length: Int): Unit =
    Canvas.checkArrayRange(dest, destOffset, length)
    val i = at(offset, length)
    System.arraycopy(array, i, dest, destOffset, length)

  override def readBytes(offset: Long, dest: Canvas, destOffset: Long, length: Long): Unit =
    checkRange(offset, length)
    dest.writeBytes(destOffset, array, arrayIndex(offset), length.toInt)

  override def writeByte(offset: Long, v: Byte): Unit = array(at(offset, 1)) = v

  override def writeShort(offset: Long, v: Short): Unit = HeapBytes.putShort(
    array,
    at(offset, 2),
    v
  )

  override def writeInt(offset: Long, v: Int): Unit   = HeapBytes.putInt(array, at(offset, 4), v)
  override def writeLong(offset: Long, v: Long): Unit = HeapBytes.putLong(array, at(offset, 8), v)

  override def writeBytes(offset: Long, src: Array[Byte], srcOffset: Int, length: Int): Unit =
    Canvas.checkArrayRange(src, srcOffset, length)
    val i = at(offset, length)
    System.arraycopy(src, srcOffset, array, i, length)

  override def readShorts(offset: Long, dest: Array[Short], destOffset: Int, length: Int): Unit =
    checkValues(offset, dest.length, destOffset, length, 2)
    LittleEndian.shorts(array, arrayIndex(offset), dest, destOffset, length)

  override def writeShorts(offset: Long, src: Array[Short], srcOffset: Int, length: Int): Unit =
    checkValues(offset, src.length, srcOffset, length, 2)
    LittleEndian.putShorts(array, arrayIndex(offset), src, srcOffset, length)

  override def readInts(offset: Long, dest: Array[Int], destOffset: Int, length: Int): Unit =
    checkValues(offset, dest.length, destOffset, length, 4)
    LittleEndian.ints(array, arrayIndex(offset), dest, destOffset, length)

  override def writeInts(offset: Long, src: Array[Int], srcOffset: Int, length: Int): Unit =
    checkValues(offset, src.length, srcOffset, length, 4)
    LittleEndian.putInts(array, arrayIndex(offset), src, srcOffset, length)

  override def readLongs(offset: Long, dest: Array[Long], destOffset: Int, length: Int): Unit =
    checkValues(offset, dest.length, destOffset, length, 8)
    LittleEndian.longs(array, arrayIndex(offset), dest, destOffset, length)

  override def writeLongs(offset: Long, src: Array[Long], srcOffset: Int, length: Int): Unit =
    checkValues(offset, src.length, srcOffset, length, 8)
    LittleEndian.putLongs(array, arrayIndex(offset), src, srcOffset, length)

  override def readFloats(offset: Long, dest: Array[Float], destOffset: Int, length: Int): Unit =
    checkValues(offset, dest.length, destOffset, length, 4)
    LittleEndian.floats(array, arrayIndex(offset), dest, destOffset, length)

  override def writeFloats(offset: Long, src: Array[Float], srcOffset: Int, length: Int): Unit =
    checkValues(offset, src.length, srcOffset, length, 4)
    LittleEndian.putFloats(array, arrayIndex(offset), src, srcOffset, length)

  override def readDoubles(offset: Long, dest: Array[Double], destOffset: Int, length: Int): Unit =
    checkValues(offset, dest.length, destOffset, length, 8)
    LittleEndian.doubles(array, arrayIndex(offset), dest, destOffset, length)

  override def writeDoubles(offset: Long, src: Array[Double], srcOffset: Int, length: Int): Unit =
    checkValues(offset, src.length, srcOffset, length, 8)
    LittleEndian.putDoubles(array, arrayIndex(offset), src, srcOffset, length)

  override def fill(offset: Long, length: Long, value: Byte): Unit =
    checkRange(offset, length)
    val i = arrayIndex(offset)
    java.util.Arrays.fill(array, i, i + length.toInt, value)

  override def slice(offset: Long, length: Long): Canvas =
    checkRange(offset, length)
    HeapCanvas(array, arrayIndex(offset), length.toInt)

  override def close(): Unit = ()

end HeapCanvas
