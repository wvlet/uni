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
package wvlet.uni.cli

import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

class DisplayWidthPropertyTest extends UniTest:

  private val codePoint: Gen[String] = Gen
    .frequency(
      4 -> Gen.chooseNum(0x20, 0x7e),
      2 -> Gen.chooseNum(0x3040, 0x30ff),   // Hiragana and katakana
      2 -> Gen.chooseNum(0x4e00, 0x9fff),   // CJK ideographs
      1 -> Gen.chooseNum(0x1f600, 0x1f64f), // emoji, outside of the BMP
      1 -> Gen.chooseNum(0x300, 0x36f)      // combining marks
    )
    .map(cp => String(Character.toChars(cp)))

  private val text: Gen[String] = Gen.listOf(codePoint).map(_.mkString)

  test("the width of joined texts is the sum of their widths") {
    forAll(text, text) { (a, b) =>
      DisplayWidth.of(a + b) shouldBe DisplayWidth.of(a) + DisplayWidth.of(b)
    }
  }

  test("colors and links don't change the width") {
    forAll(text, text) { (a, b) =>
      val styled =
        s"\u001b[1;31m${a}\u001b[0m\u001b]8;;http://example.com\u0007${b}\u001b]8;;\u0007"
      DisplayWidth.stripAnsi(styled) shouldBe a + b
      DisplayWidth.of(styled) shouldBe DisplayWidth.of(a + b)
    }
  }

end DisplayWidthPropertyTest
