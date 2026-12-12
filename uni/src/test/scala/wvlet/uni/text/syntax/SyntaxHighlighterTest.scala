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
package wvlet.uni.text.syntax

import wvlet.uni.test.UniTest
import wvlet.uni.text.syntax.TokenKind.*

class SyntaxHighlighterTest extends UniTest:

  private def kinds(line: String, lang: Language, state: LineState = LineState.initial) = lang
    .tokenizer
    .tokenizeLine(line, state)
    .tokens
    .map(t => line.substring(t.start, t.end) -> t.kind)

  test("SQL keywords, types, and constants are colored case-insensitively") {
    kinds("SELECT cast(x AS varchar), null FROM t", Language.sql) shouldBe
      IndexedSeq(
        "SELECT"  -> Keyword,
        " "       -> Text,
        "cast"    -> Keyword,
        "("       -> Punctuation,
        "x"       -> Identifier,
        " "       -> Text,
        "AS"      -> Keyword,
        " "       -> Text,
        "varchar" -> Type,
        "),"      -> Punctuation,
        " "       -> Text,
        "null"    -> Constant,
        " "       -> Text,
        "FROM"    -> Keyword,
        " "       -> Text,
        "t"       -> Identifier
      )
  }

  test("a SQL string keeps its doubled quote and a line comment runs to the end") {
    kinds("'it''s' -- note", Language.sql) shouldBe
      IndexedSeq("'it''s'" -> String, " " -> Text, "-- note" -> Comment)
  }

  test("a SQL comment right after an operator is still a comment") {
    kinds("1+-- note", Language.sql) shouldBe
      IndexedSeq("1" -> Number, "+" -> Operator, "-- note" -> Comment)
    kinds("a<>/* x */", Language.sql) shouldBe
      IndexedSeq("a" -> Identifier, "<>" -> Operator, "/* x */" -> Comment)
  }

  test("a block comment carries its state to the next line and ends there") {
    val first = Language.sql.tokenizer.tokenizeLine("select /* start", LineState.initial)
    first.endState shouldBe LineState(List("comment", "root"))
    val second = Language.sql.tokenizer.tokenizeLine("end */ 1", first.endState)
    second.endState shouldBe LineState.initial
    kinds("end */ 1", Language.sql, first.endState) shouldBe
      IndexedSeq("end */" -> Comment, " " -> Text, "1" -> Number)
  }

  test("JSON keys are properties, apart from their colon") {
    kinds("""{"a": [1, true, "x"]}""", Language.json) shouldBe
      IndexedSeq(
        "{"     -> Punctuation,
        "\"a\"" -> Property,
        ":"     -> Punctuation,
        " "     -> Text,
        "["     -> Punctuation,
        "1"     -> Number,
        ","     -> Punctuation,
        " "     -> Text,
        "true"  -> Constant,
        ","     -> Punctuation,
        " "     -> Text,
        "\"x\"" -> String,
        "]}"    -> Punctuation
      )
  }

  test("a JSON string value with a colon stays a string") {
    kinds("""{"url": "https://x"}""", Language.json) shouldBe
      IndexedSeq(
        "{"             -> Punctuation,
        "\"url\""       -> Property,
        ":"             -> Punctuation,
        " "             -> Text,
        "\"https://x\"" -> String,
        "}"             -> Punctuation
      )
    kinds(""""open""", Language.json) shouldBe IndexedSeq("\"open" -> String)
  }

  test("a custom language defined by rules colors its own syntax") {
    val ini = Language("ini")
      .withTokenizer(
        RuleTokenizer(
          SyntaxState(
            "root",
            Seq(
              SyntaxRule(";.*", Comment),
              SyntaxRule("\\[[^\\]]*\\]", Tag),
              SyntaxRule.groups("([A-Za-z_]+)(\\s*)(=)", Property, Text, Operator)
            )
          )
        )
      )
      .withLineComment(";")
    kinds("[core]", ini) shouldBe IndexedSeq("[core]" -> Tag)
    kinds("name = x ; c", ini) shouldBe
      IndexedSeq("name" -> Property, " " -> Text, "=" -> Operator, " x " -> Text, "; c" -> Comment)
  }

  test("toHtml wraps tokens in uni-code classes and escapes HTML") {
    SyntaxHighlighter.toHtml("select '<b>'\n-- &", Language.sql) shouldBe
      "<span class=\"uni-code-keyword\">select</span> <span class=\"uni-code-string\">'&lt;b&gt;'</span>\n" +
      "<span class=\"uni-code-comment\">-- &amp;</span>"
  }

  test("plain text is one text token per line") {
    Tokenizer.plain.tokenizeAll("a\n\nb") shouldBe
      IndexedSeq(IndexedSeq(Token(0, 1, Text)), IndexedSeq.empty, IndexedSeq(Token(0, 1, Text)))
  }

end SyntaxHighlighterTest
