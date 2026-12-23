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

/**
  * A java.util.Random backed by the crypto source of the JavaScript runtime. The source is opened
  * on the first use, so code that never needs a random number loads without one. When the runtime
  * has no crypto source, every use fails rather than returning predictable numbers.
  */
private[util] class JSSecureRandom(open: () => java.util.Random) extends java.util.Random(0L):

  private lazy val source: java.util.Random = open()

  // The source has its own seed. java.util.Random's constructor also calls this
  override def setSeed(x: Long): Unit = ()

  override def nextBytes(bytes: Array[Byte]): Unit = source.nextBytes(bytes)

  override protected def next(numBits: Int): Int =
    if numBits <= 0 then
      0
    else
      source.nextInt() >>> (32 - numBits)

end JSSecureRandom
