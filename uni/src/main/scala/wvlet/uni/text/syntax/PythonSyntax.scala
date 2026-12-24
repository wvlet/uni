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

/**
  * Python 3. Triple-quoted strings span lines; an f-string colors its `{...}` fields as code.
  */
private[syntax] object PythonSyntax:
  private val keywords: Set[String] =
    """and as assert async await break case class continue def del elif else except finally for
      |from global if import in is lambda match nonlocal not or pass raise return try while with
      |yield""".stripMargin.split("\\s+").toSet

  private val constants: Set[String] = Set("True", "False", "None", "NotImplemented", "Ellipsis")

  private val builtinTypes: Set[String] =
    """bool bytearray bytes complex dict float frozenset int list object set str tuple type"""
      .split("\\s+")
      .toSet

  private val builtins: Set[String] =
    """abs all any callable chr dir enumerate filter format getattr globals hasattr hash id input
      |isinstance issubclass iter len locals map max min next open ord print range repr reversed
      |round setattr sorted sum super vars zip""".stripMargin.split("\\s+").toSet

  private val ident = "[A-Za-z_][A-Za-z0-9_]*"

  private def word(w: String): TokenKind =
    if keywords(w) then
      Keyword
    else if constants(w) then
      Constant
    else if builtinTypes(w) then
      Type
    else if builtins(w) then
      Function
    else if w.charAt(0).isUpper then
      Type
    else
      Identifier

  // String prefixes: f-strings (with `{...}` fields) and the rest (raw, bytes, unicode)
  private val fPrefix     = "(?:[fF][rR]?|[rR][fF])"
  private val plainPrefix = "(?:[rRbBuU]|[rR][bB]|[bB][rR])?"

  private val code: Seq[SyntaxRule] = Seq(
    SyntaxRule("#.*", Comment),
    SyntaxRule(s"${fPrefix}\"\"\"", String).push("fdtriple"),
    SyntaxRule(s"${fPrefix}'''", String).push("fstriple"),
    SyntaxRule(s"${plainPrefix}\"\"\"", String).push("dtriple"),
    SyntaxRule(s"${plainPrefix}'''", String).push("striple"),
    SyntaxRule(s"${fPrefix}\"", String).push("fdquote"),
    SyntaxRule(s"${fPrefix}'", String).push("fsquote"),
    SyntaxRule(s"${plainPrefix}${Loops.quoted('"')}\"?", String),
    SyntaxRule(s"${plainPrefix}${Loops.quoted('\'')}'?", String),
    SyntaxRule(
      "(?:0[xX][0-9a-fA-F_]+|0[oO][0-7_]+|0[bB][01_]+|(?:[0-9][0-9_]*(?:\\.[0-9_]*)?|\\.[0-9][0-9_]*)(?:[eE][-+]?[0-9_]+)?[jJ]?)",
      Number
    ),
    SyntaxRule(s"@${ident}(?:\\.${ident})${Loops.any}", Tag),
    SyntaxRule.groups(s"(def)(\\s+)(${ident})", Keyword, Text, Function),
    SyntaxRule.groups(s"(class)(\\s+)(${ident})", Keyword, Text, Type),
    SyntaxRule.groups(s"(\\.)(${ident})", Punctuation, Identifier),
    // `match` and `case` are keywords only as statements, not as names such as `match = re.search(...)`
    SyntaxRule.groups("(match|case)(\\s*)([=:])", Identifier, Text, Operator),
    SyntaxRule.groups("(match|case)([.,)\\]])", Identifier, Punctuation),
    SyntaxRule.classify(ident)(word),
    // One character at a time, so a comment right after an operator (`a+# x`) still starts
    SyntaxRule("[-+*/%<>=!|&^~:@]", Operator),
    SyntaxRule("[(),.;\\[\\]{}\\\\]", Punctuation)
  )

  // The literal text of an f-string, around its `{...}` fields
  private def fstring(close: String, other: String): Seq[SyntaxRule] = Seq(
    SyntaxRule(close, String).pop,
    SyntaxRule("\\\\.", String),
    SyntaxRule("\\{\\{|\\}\\}", String),
    SyntaxRule("\\{", Punctuation).push("field"),
    SyntaxRule(s"[^\\\\{}${other}]+", String)
  )

  private def triple(close: String, other: String): Seq[SyntaxRule] = Seq(
    SyntaxRule(close, String).pop,
    SyntaxRule("\\\\.", String),
    SyntaxRule(s"[^\\\\${other}]+", String)
  )

  val language: Language = Language(
    "python",
    LineScopedTokenizer(
      RuleTokenizer(
        SyntaxState("root", code),
        SyntaxState(
          "field",
          Seq(SyntaxRule("\\{", Punctuation).push("field"), SyntaxRule("\\}", Punctuation).pop) ++
            code
        ),
        SyntaxState("fdquote", fstring("\"", "\""), String),
        SyntaxState("fsquote", fstring("'", "'"), String),
        SyntaxState("fdtriple", fstring("\"\"\"", "\""), String),
        SyntaxState("fstriple", fstring("'''", "'"), String),
        SyntaxState("dtriple", triple("\"\"\"", "\""), String),
        SyntaxState("striple", triple("'''", "'"), String)
      ),
      Set("fdquote", "fsquote")
    ),
    lineComment = Some("#"),
    closingPairs = Language.defaultClosingPairs('"', '\'')
  )

end PythonSyntax
