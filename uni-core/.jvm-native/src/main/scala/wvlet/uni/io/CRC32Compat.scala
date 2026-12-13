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
package wvlet.uni.io

/** java.util.zip.CRC32: the CPU's CRC instructions on the JVM, and zlib on Scala Native */
private[io] object CRC32Compat:
  def compute(data: Array[Byte], offset: Int, length: Int): Int =
    val crc = java.util.zip.CRC32()
    crc.update(data, offset, length)
    crc.getValue.toInt

  /** java.util.zip.CRC32 keeps its own running state */
  class Incremental:
    private val crc                                               = java.util.zip.CRC32()
    def update(data: Array[Byte], offset: Int, length: Int): Unit = crc.update(data, offset, length)
    def value: Int                                                = crc.getValue.toInt
    def reset(): Unit                                             = crc.reset()
