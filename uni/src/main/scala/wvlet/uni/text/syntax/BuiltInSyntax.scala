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

private[syntax] object SqlSyntax:
  private val keywords: Set[String] =
    """add all alter analyze and anti any array as asc at between both by call cascade case cast
      |check collate column commit constraint create cross cube current current_date current_time
      |current_timestamp database deallocate default delete desc describe distinct distribution drop
      |else end escape except execute exists explain extract fetch filter first following for foreign
      |from full function grant group grouping having if ignore ilike in inner insert intersect
      |interval into is join key last lateral leading left like limit local merge natural no not
      |nulls of offset on only or order outer over partition pivot preceding prepare primary
      |qualify range recursive references rename replace respect restrict return returns revoke
      |right rollback rollup row rows schema select semi set show some start table tablesample
      |then to trailing truncate unbounded union unique unnest unpivot update use using values view
      |when where window with within without""".stripMargin.split("\\s+").toSet

  private val types: Set[String] =
    """bigint binary bit blob bool boolean char character date datetime dec decimal double float
      |hugeint int int2 int4 int8 integer json map numeric real smallint string struct text time
      |timestamp timestamptz tinyint uuid varbinary varchar""".stripMargin.split("\\s+").toSet

  private val constants: Set[String] = Set("true", "false", "null", "unknown")

  private def word(w: String): TokenKind =
    val lower = w.toLowerCase
    if keywords(lower) then
      Keyword
    else if types(lower) then
      Type
    else if constants(lower) then
      Constant
    else
      Identifier

  val language: Language = Language(
    "sql",
    RuleTokenizer(
      SyntaxState(
        "root",
        Seq(
          SyntaxRule("--.*", Comment),
          SyntaxRule("/\\*", Comment).push("comment"),
          SyntaxRule("'", String).push("string"),
          SyntaxRule(Loops.doubledOrOpen('"'), Identifier),
          SyntaxRule("`[^`]*`", Identifier),
          SyntaxRule("(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?", Number),
          SyntaxRule.classify("[A-Za-z_][A-Za-z0-9_$]*")(word),
          // One character at a time, so a comment right after an operator (`1+-- x`) still starts
          SyntaxRule("[-+*/%<>=!|&^~:]", Operator),
          SyntaxRule("[(),.;\\[\\]{}]", Punctuation)
        )
      ),
      SyntaxState(
        "string",
        Seq(SyntaxRule("[^']+", String), SyntaxRule("''", String), SyntaxRule("'", String).pop),
        String
      ),
      SyntaxState(
        "comment",
        Seq(SyntaxRule("[^*]+", Comment), SyntaxRule("\\*/", Comment).pop),
        Comment
      )
    ),
    lineComment = Some("--"),
    closingPairs = Language.defaultClosingPairs('\'', '"', '`')
  )

end SqlSyntax

private[syntax] object JsonSyntax:
  // A string, and one still open at the end of the line, which colors as a string while typed
  private val open      = Loops.quoted('"')
  private val closedStr = s"${open}\""
  private val str       = s"${closedStr}|${open}$$"

  val language: Language = Language(
    "json",
    RuleTokenizer(
      SyntaxState(
        "root",
        Seq(
          SyntaxRule.groups(s"(${closedStr})(\\s*)(:)", Property, Text, Punctuation),
          SyntaxRule(str, String),
          SyntaxRule("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][-+]?[0-9]+)?", Number),
          SyntaxRule("true|false|null", Constant),
          SyntaxRule("[{}\\[\\],:]", Punctuation),
          SyntaxRule("[^\\s{}\\[\\],:\"]+", Invalid)
        )
      )
    ),
    closingPairs = Language.defaultClosingPairs('"')
  )

end JsonSyntax
