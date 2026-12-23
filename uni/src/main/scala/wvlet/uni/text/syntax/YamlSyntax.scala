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
  * YAML. A block scalar (`|` or `>`) runs while lines are indented deeper than the key or `-` that
  * owns it, so its state records that column, as in `block:2`. A plain scalar goes on the same way,
  * as in `plain:2`, until a comment or a key. A quoted string still open at the end of a line
  * continues on the next one.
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

  private val marker = "(---|\\.\\.\\.)(\\s.*)?".r

  // The column that a scalar left open at the end of `line` must stay right of: that of its key, or
  // of its `-`. A scalar with neither belongs to a line above, or to the document after `---`, so
  // it can go on at its own column.
  private def ownerIndentOf(line: String, tokens: IndexedSeq[Token]): Int =
    var node = -1
    var i    = indentOf(line, 0)
    while i + 1 < line.length && line.charAt(i) == '-' && line.charAt(i + 1) == ' ' do
      node = i
      i = indentOf(line, i + 1)
    if tokens.exists(_.kind == Property) then
      i
    else if node >= 0 then
      node
    else if marker.matches(line) then
      -1
    else
      i - 1

  // Whether `line` ends in a plain scalar that the next line may continue: no comment ends it, and
  // it isn't in an open `[` or `{`
  private def endsInPlain(line: String, tokens: IndexedSeq[Token]): Boolean =
    val brackets = tokens.filter(_.kind == Punctuation).flatMap(t => line.substring(t.start, t.end))
    !tokens.lastOption.exists(_.kind == Comment) &&
    brackets.count("[{".contains(_)) <= brackets.count("]}".contains(_))

  private def indentOf(line: String, from: Int): Int =
    var i = from
    while i < line.length && line.charAt(i) == ' ' do
      i += 1
    i

  // Whether `line` goes on with the scalar whose owner is at column `owner`
  private def continues(line: String, owner: Int): Boolean =
    indentOf(line, 0) > owner && !marker.matches(line)

  private val tokenizer: Tokenizer =
    (line: String, state: LineState) =>
      state.top match
        case s if s.startsWith("block:") =>
          if line.trim.isEmpty || continues(line, s.stripPrefix("block:").toInt) then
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
        case s if s.startsWith("plain:") =>
          val fresh = tokenize(line, LineState.initial)
          if line.trim.isEmpty then
            LineTokens(fresh.tokens, state)
          else if fresh.tokens.exists(_.kind == Property) ||
            !continues(line, s.stripPrefix("plain:").toInt)
          then
            // A key can't be in a plain scalar: it is one being typed at another indentation
            fresh
          else
            continuePlain(line, state)
        case s if quotes(s) =>
          tokenize(line, LineState(List(s, "line")))
        case _ =>
          tokenize(line, LineState.initial)

  // A line inside a plain scalar: its text, whatever it looks like, up to a comment, which ends it
  private def continuePlain(line: String, state: LineState): LineTokens =
    val start   = indentOf(line, 0)
    val comment =
      if line.charAt(start) == '#' then
        start
      else
        (start + 1 until line.length)
          .find(i => line.charAt(i) == '#' && line.charAt(i - 1).isWhitespace)
          .getOrElse(line.length)
    LineTokens(
      IndexedSeq(
        Token(0, start, Text),
        Token(start, comment, String),
        Token(comment, line.length, Comment)
      ).filter(_.length > 0),
      if comment < line.length then
        LineState.initial
      else
        state
    )

  private def tokenize(line: String, start: LineState): LineTokens =
    val lt  = rules.tokenizeLine(line, start)
    val top = lt.endState.top
    lt.copy(endState =
      if top == "block" then
        LineState.initial.push(s"block:${ownerIndentOf(line, lt.tokens)}")
      else if quotes(top) then
        LineState.initial.push(top)
      else if top == "plain" && endsInPlain(line, lt.tokens) then
        LineState.initial.push(s"plain:${ownerIndentOf(line, lt.tokens)}")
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
