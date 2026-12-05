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
package wvlet.uni.util

import java.util.UUID

private[util] object UUIDv4Compat:
  // Stateless (each call reads the OS CSPRNG), so one instance is safe to share across threads
  private val random = NativeSecureRandom()

  def newUUID(): UUID =
    val b = new Array[Byte](16)
    random.nextBytes(b)
    b(6) = ((b(6) & 0x0f) | 0x40).toByte // version 4
    b(8) = ((b(8) & 0x3f) | 0x80).toByte // IETF variant
    var msb = 0L
    var lsb = 0L
    var i   = 0
    while i < 8 do
      msb = (msb << 8) | (b(i) & 0xff)
      lsb = (lsb << 8) | (b(i + 8) & 0xff)
      i += 1
    UUID(msb, lsb)
