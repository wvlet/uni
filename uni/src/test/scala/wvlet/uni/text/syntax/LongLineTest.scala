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

/** Lines of over 100,000 characters, as in generated code, must not overflow the regex engine */
class LongLineTest extends UniTest:
  private val minLength = 100000

  private def long(part: String): String = part * (minLength / part.length + 1)

  private def tokens(line: String, lang: Language): IndexedSeq[(Int, TokenKind)] = lang
    .tokenizer
    .tokenizeLine(line, LineState.initial)
    .tokens
    .map(t => t.length -> t.kind)

  private def check(lang: Language, kind: TokenKind)(lines: String*): Unit = lines.foreach { line =>
    (line.length >= minLength) shouldBe true
    tokens(line, lang) shouldBe IndexedSeq(line.length -> kind)
  }

  // Text, escapes only, and JSON in a string
  private val parts = Seq("a", "\\n", "{\\\"key\\\": 12}, ")

  private def strings(quote: String): Seq[String] = parts.flatMap { p =>
    val open = s"${quote}${long(p)}"
    Seq(open, s"${open}${quote}")
  }

  test("strings with escapes") {
    Seq(Language.typescript, Language.javascript, Language.css, Language.python).foreach { lang =>
      check(lang, String)((strings("\"") ++ strings("'"))*)
    }
    Seq(Language.java, Language.scala, Language.json, Language.toml, Language.yaml).foreach {
      lang =>
        check(lang, String)(strings("\"")*)
    }
  }

  test("strings with doubled quotes") {
    check(Language.yaml, String)(s"'${long("it''s ")}'")
    check(Language.sql, Identifier)(s"\"${long("a\"\"b")}\"")
    // Without a closing quote, the name ends at the last doubled one
    val open = s"\"${long("a\"\"b")}"
    tokens(open, Language.sql).head shouldBe (open.length - 2 -> Identifier)
    tokens(s"'${long("it''s ")}", Language.yaml).map(_._2).toSet shouldBe Set(String)
  }

  test("object keys") {
    val key = s"\"${long("\\u00e9 ")}\""
    tokens(s"${key}:", Language.json) shouldBe IndexedSeq(key.length -> Property, 1 -> Punctuation)
    tokens(s"${key}:", Language.yaml) shouldBe IndexedSeq(key.length -> Property, 1 -> Punctuation)
    tokens(s"${key}=", Language.toml) shouldBe IndexedSeq(key.length -> Property, 1 -> Operator)
    val dotted = s"${long("ab.")}c"
    tokens(s"${dotted}=", Language.toml) shouldBe
      IndexedSeq(dotted.length -> Property, 1 -> Operator)
  }

  test("a YAML plain scalar and key") {
    val text = s"${long("some words ")}end"
    tokens(text, Language.yaml).map(_._1).sum shouldBe text.length
    tokens(s"${text}  :", Language.yaml) shouldBe
      IndexedSeq(text.length -> Property, 2 -> Text, 1 -> Punctuation)
  }

  test("a regular expression, a decorator, and type arguments") {
    val regex = s"/[${long("\\xAA")}]${long("a|\\d")}/u"
    tokens(s"=${regex}", Language.javascript) shouldBe
      IndexedSeq(1 -> Operator, regex.length -> String)
    check(Language.typescript, Tag)(s"@a${long(".b")}")
    check(Language.java, Tag)(s"@a${long(".b")}")
    check(Language.python, Tag)(s"@a${long(".b")}")
    val types = s"<${long("A<B>, ")}>"
    Language
      .typescript
      .tokenizer
      .tokenizeLine(s"=<Select${types}", LineState.initial)
      .tokens
      .last
      .kind shouldBe Type
  }

  test("Markdown spans, thematic breaks, and a nested CSS selector") {
    check(Language.markdown, Punctuation)(long("-"), long("* "), long("_"))
    check(Language.markdown, String)(s"``${long("a`b")}``")
    check(Language.markdown, Keyword)(s"**${long("a*b")}**", s"__${long("a_b")}__")
    check(Language.markdown, Text)(s"a${long("_b")}")
    val nested = s"a { a${long("[b] ")}{"
    Language.css.tokenizer.tokenizeLine(nested, LineState.initial).endState.stack.size shouldBe 3
  }

  // The example of RuleTokenizer's Scaladoc and docs/dom/code-editor.md
  test("a custom language with a state for strings") {
    val rules = RuleTokenizer(
      SyntaxState("root", Seq(SyntaxRule("\"", String).push("string"))),
      SyntaxState(
        "string",
        Seq(
          SyntaxRule("\"", String).pop,
          SyntaxRule("[^\"\\\\]+", String),
          SyntaxRule("\\\\.", Constant)
        ),
        String
      )
    )
    val lang = Language("custom").withTokenizer(rules)
    parts.foreach { p =>
      val body     = long(p)
      val closed   = rules.tokenizeLine(s"\"${body}\"", LineState.initial)
      val expected = body.sliding(2).count(_ == "\\n") + body.sliding(2).count(_ == "\\\"")
      closed.endState shouldBe LineState.initial
      closed.tokens.map(_.length).sum shouldBe body.length + 2
      closed.tokens.filter(_.kind == Constant).map(_.length).sum shouldBe expected * 2
      rules.tokenizeLine(s"\"${body}", LineState.initial).endState.top shouldBe "string"
    }
    check(lang, String)(s"\"${long("a")}\"")
    // An escaped quote doesn't end the string
    tokens("\"a\\\"b\"", lang) shouldBe IndexedSeq(2 -> String, 2 -> Constant, 2 -> String)
    // Strings that end with their line
    val singleLineStrings: Tokenizer =
      (line, state) =>
        val tokens = rules.tokenizeLine(line, state)
        if tokens.endState.top == "string" then
          tokens.copy(endState = tokens.endState.pop)
        else
          tokens
    singleLineStrings.tokenizeAll("\"open\nx").last.map(_.kind) shouldBe IndexedSeq(Text)
  }

end LongLineTest
