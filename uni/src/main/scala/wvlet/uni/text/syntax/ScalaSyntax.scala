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

import wvlet.uni.text.syntax.TokenKind.*

private[syntax] object ScalaSyntax:
  private val keywords: Set[String] =
    """abstract as case catch class def derives do else end enum export extends extension final
      |finally for given if implicit import infix inline lazy match new object opaque open override
      |package private protected return sealed super then this throw trait transparent try type
      |using val var while with yield""".stripMargin.split("\\s+").toSet

  private val constants: Set[String] = Set("true", "false", "null")

  private val ident = "[A-Za-z_$][A-Za-z0-9_$]*"

  private def word(w: String): TokenKind =
    if keywords(w) then
      Keyword
    else if constants(w) then
      Constant
    else if w.charAt(0).isUpper then
      Type
    else
      Identifier

  private val code: Seq[SyntaxRule] = Seq(
    SyntaxRule("//.*", Comment),
    SyntaxRule("/\\*", Comment).push("comment"),
    SyntaxRule.groups(s"(${ident})(\"\"\")", Function, String).push("itriple"),
    SyntaxRule("\"\"\"", String).push("triple"),
    SyntaxRule.groups(s"(${ident})(\")", Function, String).push("istring"),
    // Closed at the end of the line when the quote is still open, as Scala strings can't span lines
    SyntaxRule("\"(?:[^\"\\\\]|\\\\.)*\"?", String),
    SyntaxRule("'(?:[^'\\\\]|\\\\.)'", String),
    SyntaxRule(
      "(?:0[xX][0-9a-fA-F_]+|[0-9][0-9_]*(?:\\.[0-9][0-9_]*)?(?:[eE][-+]?[0-9]+)?|\\.[0-9]+)[lLfFdD]?",
      Number
    ),
    SyntaxRule("@[A-Za-z_][A-Za-z0-9_.]*", Tag),
    SyntaxRule.groups(s"(def)(\\s+)(${ident})", Keyword, Text, Function),
    SyntaxRule.groups(s"(class|trait|object|enum|type)(\\s+)(${ident})", Keyword, Text, Type),
    SyntaxRule.classify(ident)(word),
    SyntaxRule("`[^`]+`", Identifier),
    // One character at a time, so a comment right after an operator (`a+// x`) still starts
    SyntaxRule("[-+*/%<>=!|&^~:?#\\\\@']", Operator),
    SyntaxRule("[(),.;\\[\\]{}]", Punctuation)
  )

  // `$x`, `$$`, and `${...}` inside an interpolated string
  private val splices: Seq[SyntaxRule] = Seq(
    SyntaxRule("\\$\\{", Punctuation).push("splice"),
    SyntaxRule("\\$\\$", String),
    SyntaxRule("\\$[A-Za-z_][A-Za-z0-9_]*", Variable)
  )

  val language: Language = Language(
    "scala",
    LineScopedTokenizer(
      RuleTokenizer(
        SyntaxState("root", code),
        // Braces nest inside a splice, so a block like `${xs.map { x => x }}` ends at its own `}`
        SyntaxState(
          "splice",
          Seq(SyntaxRule("\\{", Punctuation).push("splice"), SyntaxRule("\\}", Punctuation).pop) ++
            code
        ),
        SyntaxState(
          "istring",
          Seq(SyntaxRule("\"", String).pop, SyntaxRule("\\\\.", String)) ++ splices ++
            Seq(SyntaxRule("[^\"\\\\$]+", String)),
          String
        ),
        SyntaxState(
          "itriple",
          Seq(SyntaxRule("\"{3,}", String).pop) ++ splices ++ Seq(SyntaxRule("[^\"$]+", String)),
          String
        ),
        SyntaxState(
          "triple",
          Seq(SyntaxRule("\"{3,}", String).pop, SyntaxRule("[^\"]+", String)),
          String
        ),
        // Scala block comments nest
        SyntaxState(
          "comment",
          Seq(
            SyntaxRule("/\\*", Comment).push("comment"),
            SyntaxRule("\\*/", Comment).pop,
            SyntaxRule("[^*/]+", Comment)
          ),
          Comment
        )
      ),
      Set("istring")
    ),
    lineComment = Some("//"),
    closingPairs = Language.defaultClosingPairs('"')
  )

end ScalaSyntax
