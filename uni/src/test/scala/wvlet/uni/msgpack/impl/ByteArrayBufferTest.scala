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
package wvlet.uni.msgpack.impl

import wvlet.uni.test.UniTest
import wvlet.uni.test.empty
import wvlet.uni.test.defined

/**
  */
class ByteArrayBufferTest extends UniTest:

  test("have ReadBuffer API") {
    val b = ByteArrayBuffer.newBuffer(1024)
  }

  test("return bytes that later writes do not change") {
    // 62 characters take 64 bytes, which exactly fill the first buffer
    for len <- Seq(61, 62, 63) do
      val packer = PureScalaBufferPacker()
      packer.packString("a" * len)
      val first    = packer.toByteArray
      val expected = first.clone
      packer.clear
      packer.packInt(1)
      first shouldBe expected
      packer.toByteArray shouldBe Array[Byte](1)
  }

  test("keep returned bytes when the packer goes on without clear") {
    val packer = PureScalaBufferPacker()
    packer.packString("a" * 62)
    val first    = packer.toByteArray
    val expected = first.clone
    packer.packInt(1)
    first shouldBe expected
    packer.toByteArray shouldBe expected :+ 1.toByte
    packer.clear
    packer.packInt(2)
    first shouldBe expected
    packer.toByteArray shouldBe Array[Byte](2)
  }

  test("copy a range that ends at the end of the buffer") {
    val array = Array.tabulate[Byte](8)(_.toByte)
    ByteArrayBuffer(array).toByteArray(5, 3) shouldBe Array[Byte](5, 6, 7)
    ByteArrayBuffer(array).toByteArray(8, 0) shouldBe Array.emptyByteArray
    ByteArrayBuffer.fromArray(array, 4, 4).toByteArray(0, 4) shouldBe Array[Byte](4, 5, 6, 7)
  }

end ByteArrayBufferTest
