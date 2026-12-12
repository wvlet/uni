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
  * YAML. A block scalar (`|` or `>`) runs while lines are indented deeper than the line that
  * started it, so its state records that indentation, as in `block:2`. A quoted string still open
  * at the end of a line continues on the next one.
  */
private[syntax] object YamlSyntax:
  private val constants: Set[String] = Set("true", "false", "null", "yes", "no", "on", "off", "~")

  private val number =
    "[-+]?(?:[0-9][0-9_]*(?:\\.[0-9]*)?(?:[eE][-+]?[0-9]+)?|\\.[0-9]+|0x[0-9a-fA-F]+|\\.inf|\\.nan)"
      .r

  private def scalar(w: String): TokenKind =
    val lower = w.toLowerCase
    if constants(lower) then
      Constant
    else if number.matches(lower) then
      Number
    else
      String

  private val dq    = "\"(?:[^\"\\\\]|\\\\.)*\""
  private val sq    = "'(?:[^']|'')*'"
  private val endOf = "(\\s+|$)"

  private val value: Seq[SyntaxRule] = Seq(
    // A `#` starts a comment only at the start of a token, as no rule below ends right before one
    SyntaxRule("#.*", Comment),
    SyntaxRule.groups(s"(${dq}|${sq})(\\s*)(:)${endOf}", Property, Text, Punctuation, Text),
    SyntaxRule.groups(
      s"([^\\s#'\"\\[\\]{},:&*!|>%@`-][^#:]*?|-[^\\s#:][^#:]*?)(\\s*)(:)${endOf}",
      Property,
      Text,
      Punctuation,
      Text
    ),
    SyntaxRule.groups(s"(-)${endOf}", Punctuation, Text),
    SyntaxRule.groups("([|>][-+0-9]*)(\\s*)(#.*)?$", Operator, Text, Comment).push("block"),
    SyntaxRule(dq, String),
    SyntaxRule(sq, String),
    SyntaxRule("\"", String).push("dquote"),
    SyntaxRule("'", String).push("squote"),
    SyntaxRule("[&*][^\\s,\\[\\]{}]+", Variable),
    SyntaxRule("![^\\s,\\[\\]{}]*", Tag),
    SyntaxRule("[\\[\\]{},?:]", Punctuation),
    // After a plain word, a quote is part of the scalar, as in `say "hi`
    SyntaxRule.classify("[^\\s,\\[\\]{}]+")(scalar).switchTo("plain")
  )

  private val rules = RuleTokenizer(
    // The start of a line: document markers and directives, then the rest of the line
    SyntaxState(
      "root",
      Seq(
        SyntaxRule.groups("(---|\\.\\.\\.)(\\s+|$)", Keyword, Text).switchTo("line"),
        SyntaxRule("%.*", Keyword),
        SyntaxRule("", Text).switchTo("line")
      )
    ),
    SyntaxState("line", value),
    SyntaxState(
      "plain",
      Seq(
        SyntaxRule("#.*", Comment),
        SyntaxRule("[,\\]}]", Punctuation).switchTo("line"),
        SyntaxRule.classify("[^\\s,\\[\\]{}]+")(scalar)
      )
    ),
    SyntaxState(
      "dquote",
      Seq(
        SyntaxRule("\"", String).pop,
        SyntaxRule("\\\\.", String),
        SyntaxRule("[^\"\\\\]+", String)
      ),
      String
    ),
    SyntaxState(
      "squote",
      Seq(SyntaxRule("''", String), SyntaxRule("'", String).pop, SyntaxRule("[^']+", String)),
      String
    )
  )

  private val quotes = Set("dquote", "squote")

  // The column of the node that owns a block: the key past `- ` indicators, or the last `-`
  private def blockIndentOf(line: String): Int =
    var node = indentOf(line, 0)
    var i    = node
    while i + 1 < line.length && line.charAt(i) == '-' && line.charAt(i + 1) == ' ' do
      node = i
      i = indentOf(line, i + 1)
    if i < line.length && (line.charAt(i) == '|' || line.charAt(i) == '>') then
      node
    else
      i

  private def indentOf(line: String, from: Int): Int =
    var i = from
    while i < line.length && line.charAt(i) == ' ' do
      i += 1
    i

  private val tokenizer: Tokenizer =
    (line: String, state: LineState) =>
      state.top match
        case s if s.startsWith("block:") =>
          if line.trim.isEmpty || indentOf(line, 0) > s.stripPrefix("block:").toInt then
            LineTokens(
              if line.isEmpty then
                IndexedSeq.empty
              else
                IndexedSeq(Token(0, line.length, String))
              ,
              state
            )
          else
            tokenize(line, LineState.initial)
        case s if quotes(s) =>
          tokenize(line, LineState(List(s, "line")))
        case _ =>
          tokenize(line, LineState.initial)

  private def tokenize(line: String, start: LineState): LineTokens =
    val lt  = rules.tokenizeLine(line, start)
    val top = lt.endState.top
    lt.copy(endState =
      if top == "block" then
        LineState.initial.push(s"block:${blockIndentOf(line)}")
      else if quotes(top) then
        LineState.initial.push(top)
      else
        LineState.initial
    )

  val language: Language = Language(
    "yaml",
    tokenizer,
    lineComment = Some("#"),
    closingPairs = Language.defaultClosingPairs('"', '\'')
  )

end YamlSyntax
