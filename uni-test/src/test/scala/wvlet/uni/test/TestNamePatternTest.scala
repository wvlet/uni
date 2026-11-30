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
package wvlet.uni.test

import wvlet.uni.test.spi.TestConfig
import wvlet.uni.test.spi.TestNamePattern

class TestNamePatternTest extends UniTest:

  private def matches(pattern: String, levels: String*): Boolean = TestNamePattern.matches(
    pattern,
    levels.toList
  )

  test("a pattern matches anywhere in the name") {
    matches("encode", "can encode an ID") shouldBe true
    matches("Encode", "can encode an ID") shouldBe false
    matches("decode", "can encode an ID") shouldBe false
  }

  test("* stands for any text") {
    matches("enc*ID", "can encode an ID again") shouldBe true
    matches("enc*ID", "ID encoder") shouldBe false
    matches("a*a", "a") shouldBe false
    matches("*", "anything") shouldBe true
    matches("(x)*[y]", "f(x) = [y]") shouldBe true
  }

  test("' / ' separates nesting levels") {
    matches("outer / inner", "outer") shouldBe true
    matches("outer / inner", "outer", "inner 1") shouldBe true
    matches("outer / inner", "outer", "inner 1", "leaf") shouldBe true
    matches("outer / inner", "outer", "other") shouldBe false
    matches("outer / inner", "other") shouldBe false
    matches("outer", "outer", "inner") shouldBe true
    matches("* / in*1", "outer", "inner 1") shouldBe true
    matches("read / write", "read / write files") shouldBe true
    matches("write", "read / write", "leaf") shouldBe true
    matches("inner", "outer", "inner") shouldBe false
  }

  test("spaces around / are optional") {
    matches("outer/inner", "outer", "inner 1") shouldBe true
    matches("outer/inner", "outer", "other") shouldBe false
    matches("outer/inner/leaf", "outer", "inner", "leaf") shouldBe true
    matches("*/leaf", "outer", "leaf") shouldBe true
    matches("*/leaf", "outer", "other") shouldBe false
    matches("*/*", "outer", "inner") shouldBe true
    matches("/inner", "outer", "inner") shouldBe true
    // A name that contains / itself
    matches("read/write", "read/write files") shouldBe true
    matches("read/write", "other") shouldBe false
  }

  test("an argument without spaces selects nested tests") {
    val c = TestConfig.parse(Array("outer/in*1"))
    c.includesNested(List("outer", "inner 1")) shouldBe true
    c.includesNested(List("outer", "inner 2")) shouldBe false
  }

  test("plain arguments are patterns, and any of them selects a test") {
    val c = TestConfig.parse(Array("enc*ID", "-l:a.b=info", "decode"))
    c.namePatterns shouldBe List("enc*ID", "decode")
    c.warning shouldBe None
    c.includesName("encode an ID") shouldBe true
    c.includesName("decode") shouldBe true
    c.includesName("other") shouldBe false
  }

  test("-t: and patterns both have to match, and -t: does not split levels") {
    val c = TestConfig.parse(Array("-t:enc*ID", "fast"))
    c.includesName("encode an ID fast") shouldBe true
    c.includesName("encode an ID") shouldBe false
    c.includesName("fast") shouldBe false
    TestConfig.parse(Array("-t:a / b")).includesName("a") shouldBe false
  }

  test("an unknown option is reported, with the word after it") {
    val c = TestConfig.parse(Array("-u", "target/reports", "-oDF", "--log-capture", "encode"))
    c.unknownOptions shouldBe List("-u target/reports", "-oDF")
    c.namePatterns shouldBe List("encode")
    c.warning.exists(_.contains("-u target/reports, -oDF")) shouldBe true
  }

  test("an option without its value is reported") {
    TestConfig.parse(Array("--tags")).unknownOptions shouldBe List("--tags")
  }

  test("an empty argument list selects everything without a warning") {
    val c = TestConfig.parse(Array.empty[String])
    c.warning shouldBe None
    c.includesName("any") shouldBe true
  }

end TestNamePatternTest
