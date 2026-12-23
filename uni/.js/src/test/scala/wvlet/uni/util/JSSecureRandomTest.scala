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

import wvlet.uni.test.UniTest

import scala.util.Random

class JSSecureRandomTest extends UniTest:

  private def noCrypto = Random(
    JSSecureRandom(() => throw UnsupportedOperationException("no crypto"))
  )

  test("fail on use when the runtime has no crypto source") {
    val r = noCrypto
    Seq[() => Any](
      () => r.nextBytes(new Array[Byte](4)),
      () => r.nextInt(),
      () => r.nextInt(10),
      () => r.nextLong(),
      () => r.nextDouble(),
      () => r.nextInt()
    ).foreach { f =>
      intercept[UnsupportedOperationException] {
        f()
      }.getMessage shouldBe "no crypto"
    }
  }

  test("draw from the crypto source of the runtime") {
    val r = SecureRandom.getInstance
    r.self shouldMatch { case _: JSSecureRandom =>
    }
    val a = new Array[Byte](32)
    val b = new Array[Byte](32)
    r.nextBytes(a)
    r.nextBytes(b)
    a.toSeq shouldNotBe b.toSeq
    (0 until 1000).map(_ => r.nextInt(10)).toSet shouldBe (0 until 10).toSet
    (0 until 100).forall(_ => r.nextBoolean()) shouldBe false
  }

end JSSecureRandomTest
