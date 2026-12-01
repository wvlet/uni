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

import scala.scalajs.js
import scala.scalajs.js.typedarray.*

/** Node.js's `zlib.crc32` (Node 20.15+ / 22.2+) where it exists, and [[TableCRC32]] elsewhere */
private[io] object CRC32Compat:
  // A call into Node costs more than the table for short inputs
  private val MinNodeLength = 256

  private val nodeCrc32: Option[js.Function1[Uint8Array, Double]] =
    val process = js.Dynamic.global.globalThis.process
    if js.isUndefined(process) || js.isUndefined(process.getBuiltinModule) then
      None
    else
      val zlib = process.applyDynamic("getBuiltinModule")("zlib")
      if js.isUndefined(zlib) || js.isUndefined(zlib.crc32) then
        None
      else
        Some(zlib.crc32.asInstanceOf[js.Function1[Uint8Array, Double]])

  def compute(data: Array[Byte], offset: Int, length: Int): Int =
    nodeCrc32 match
      case Some(f) if length >= MinNodeLength =>
        val a = data.toTypedArray
        // The result is unsigned
        f(Uint8Array(a.buffer, a.byteOffset + offset, length)).toLong.toInt
      case _ =>
        TableCRC32.compute(data, offset, length)
