/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.ui

import wvlet.uni.test.UniTest
import wvlet.uni.text.syntax.{Language, LineState, Token}

import scala.collection.mutable.ArrayBuffer

class CodeBlocksTest extends UniTest:

  private def tokenize(
      lines: IndexedSeq[String],
      language: Language
  ): (IndexedSeq[IndexedSeq[Token]], IndexedSeq[LineState]) =
    val states = ArrayBuffer(LineState.initial)
    val tokens = lines.map { l =>
      val t = language.tokenizer.tokenizeLine(l, states.last)
      states += t.endState
      t.tokens
    }
    (tokens, states.toIndexedSeq)

  /** The blocks as (first line, last hidden line), from 1 as in the gutter */
  private def blocks(language: Language, code: String): Seq[(Int, Int)] =
    val lines            = code.split("\n", -1).toIndexedSeq
    val (tokens, states) = tokenize(lines, language)
    CodeBlocks
      .find(lines, tokens, states(_), language.closingPairs)
      .map(b => (b.line + 1, b.end + 1))

  test("a block of brackets ends before the line of the closing bracket") {
    blocks(
      Language.json,
      """{
        |  "a": [
        |    1
        |  ],
        |  "b": {}
        |}""".stripMargin
    ) shouldBe Seq(1 -> 5, 2 -> 3)
    // Without indents
    blocks(Language.javascript, "if (a) {\nb()\n} else {\nc()\n}") shouldBe Seq(1 -> 2, 3 -> 4)
    // Nothing between the brackets
    blocks(Language.javascript, "a({\n})") shouldBe Seq.empty
  }

  test("a block of deeper lines ends at its last line with text") {
    blocks(
      Language.python,
      """class A:
        |
        |    def f(self):
        |        return 1
        |
        |    def g(self):
        |        return 2
        |
        |a = A()
        |""".stripMargin
    ) shouldBe Seq(1 -> 7, 3 -> 4, 6 -> 7)
    blocks(Language.yaml, "a:\n  b:\n    - 1\n  c: 2\nd: 3") shouldBe Seq(1 -> 4, 2 -> 3)
    blocks(Language.plainText, "a\n\tb\n  c") shouldBe Seq(1 -> 3)
  }

  test("the longer block counts when a line starts two") {
    blocks(Language.scala, "def f(a: Int,\n    b: Int): Int = {\n  a + b\n}") shouldBe
      Seq(1 -> 3, 2 -> 3)
    blocks(Language.javascript, "f(a, {\n  b: 1\n}, [\n  2\n])") shouldBe Seq(1 -> 4, 3 -> 4)
  }

  test("brackets in strings and comments, and stray ones, start no block") {
    blocks(Language.javascript, "a('{')\n// {\nb('}')\n/* [ */\nc()") shouldBe Seq.empty
    blocks(Language.javascript, "a = 1 ]\n(\nb = {\nc\n}\nd") shouldBe Seq(3 -> 4)
    // The bracket that is never closed doesn't take the closing one of another kind
    blocks(Language.javascript, "{\n(\na\n}") shouldBe Seq(1 -> 3)
  }

  test("a multi-line string or comment is inside its first line and doesn't end the block") {
    val q = "\"\"\""
    blocks(
      Language.scala,
      s"def f =\n  val s = ${q}\nselect {\n    from t\n${q}\n  s\n# c"
    ) shouldBe Seq(1 -> 6, 2 -> 5)
    blocks(Language.java, "/**\n * a {\n */\nclass A {\n  int b;\n}") shouldBe Seq(1 -> 3, 4 -> 5)
    // With interpolations at the edges of its lines
    val f = s"def q(t):\n    s = f${q}\nselect *\n{where}\norder by x\n${q}\n    return s\nq(1)"
    blocks(Language.python, f) shouldBe Seq(1 -> 7, 2 -> 6)
    blocks(Language.python, f.replace("select *\n", "")) shouldBe Seq(1 -> 6, 2 -> 5)
    blocks(Language.scala, s"def f =\n  val s = s${q}a $${x}\nb\n$${y}\n${q}\n  s\nf") shouldBe
      Seq(1 -> 6, 2 -> 5)
    // Lines that only start with a string or a comment are code
    blocks(Language.yaml, "a:\n  b: \"x\"\n\"c\":\n  d: 1\n# e\nf: 1") shouldBe Seq(1 -> 2, 3 -> 4)
    blocks(Language.yaml, "a: \"x\"\nb:\n  c: 1\nd: # e\n  f:\n    g: 1") shouldBe
      Seq(2 -> 3, 4 -> 6, 5 -> 6)
    blocks(Language.python, "a = 1\n# b\n# c\n\"d\"\n'e'") shouldBe Seq.empty
    blocks(Language.html, "<script>\n  a()\n</script>\n<!-- b -->\n<p>c</p>") shouldBe Seq(1 -> 2)
    blocks(Language.markdown, "```bash\na=1\n# b\nc=2\n```") shouldBe Seq.empty
    blocks(Language.yaml, "run: |\n  a\n    b\n  c\nd: 1") shouldBe Seq(1 -> 4, 2 -> 3)
  }

  test("takes linear time in the number of open, stray, and nested brackets") {
    val n                                                  = 100000
    def check(lines: IndexedSeq[String], found: Int): Unit =
      val none = IndexedSeq.fill(lines.size)(IndexedSeq.empty[Token])
      CodeBlocks.find(lines, none, _ => LineState.initial, Language.json.closingPairs).size shouldBe
        found
    check(IndexedSeq.fill(n)("(") ++ IndexedSeq.fill(n)("]"), 0)
    check(IndexedSeq.fill(n)("(") ++ IndexedSeq.fill(n)(")"), n - 1)
    check(IndexedSeq.fill(n)("([") ++ IndexedSeq.fill(n)(")"), n - 1)
    check(IndexedSeq.tabulate(2000)(" " * _ + "a"), 1999)
  }

end CodeBlocksTest
