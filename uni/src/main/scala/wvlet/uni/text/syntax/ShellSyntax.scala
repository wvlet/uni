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
  * POSIX shell and Bash. A here-document runs until its delimiter, so its state records the
  * delimiter, as in `heredoc:EOF` (or `heredoc-:EOF` for `<<-`, which allows leading tabs). Several
  * here-documents on one line stack their states, the first on top.
  */
private[syntax] object ShellSyntax:
  private val keywords: Set[String] =
    """if then else elif fi for while until do done case esac in function select time coproc"""
      .split("\\s+")
      .toSet

  private val builtins: Set[String] =
    """alias bg break builtin cd command continue declare echo eval exec exit export false fg
      |getopts hash jobs kill let local printf pwd read readonly return set shift source test trap
      |true type typeset ulimit umask unalias unset wait""".stripMargin.split("\\s+").toSet

  private def word(w: String): TokenKind =
    if keywords(w) then
      Keyword
    else if builtins(w) then
      Function
    else if w.forall(_.isDigit) then
      Number
    else
      Text

  private val heredoc = "(<<-?)(\\s*)(['\"]?)([A-Za-z_][A-Za-z0-9_]*)(['\"]?)"

  private val variables: Seq[SyntaxRule] = Seq(
    SyntaxRule("\\$\\(\\(", Variable).push("arith"),
    SyntaxRule("\\$\\(", Variable).push("subst"),
    SyntaxRule("\\$\\{[^}]*\\}?", Variable),
    SyntaxRule("\\$(?:[A-Za-z_][A-Za-z0-9_]*|[0-9@*#?$!-])", Variable)
  )

  private val wordChar = "[^\\s'\"`$;&|<>(){}\\\\]"
  private val wordRule = SyntaxRule.classify("[^\\s#'\"`$;&|<>(){}\\\\]" + wordChar + "*")(word)

  private val code: Seq[SyntaxRule] =
    Seq(
      // A `#` starts a comment only at the start of a word: the word rule below takes `a#b` whole
      SyntaxRule("#.*", Comment),
      SyntaxRule("\"", String).push("dquote"),
      SyntaxRule("'", String).push("squote"),
      SyntaxRule("`", String).push("backtick"),
      SyntaxRule("<<<", Operator),
      SyntaxRule.groups(heredoc, Operator, Text, String, Keyword, String).push("heredoc")
    ) ++ variables ++
      Seq(
        SyntaxRule("\\\\.", Text),
        SyntaxRule.groups("([A-Za-z_][A-Za-z0-9_]*)(\\+?=)", Variable, Operator),
        SyntaxRule("[0-9]*(?:>>|>&|<&|>|<)[0-9-]*|&&|\\|\\||[|&;]", Operator),
        wordRule,
        SyntaxRule("[(){}]", Punctuation)
      )

  // A word that only starts with `w`, such as `cases`, so the next rule matches `w` as a whole word
  private def longerWord(w: String): SyntaxRule = SyntaxRule.classify(s"${w}${wordChar}+")(word)

  // In `$(...)`, `case` patterns end with an unmatched `)`, which must not end the substitution
  private val caseStart: Seq[SyntaxRule] = Seq(
    longerWord("case"),
    SyntaxRule("case", Keyword).push("casehead")
  )

  // `case x in` enters the patterns; anything else, as in `grep case f)`, leaves `case` at once
  private val caseHead: Seq[SyntaxRule] =
    Seq(
      longerWord("in"),
      SyntaxRule("in", Keyword).switchTo("substcase"),
      SyntaxRule("\\s+", Text),
      SyntaxRule("\"", String).push("dquote"),
      SyntaxRule("'", String).push("squote")
    ) ++ variables ++ Seq(wordRule, SyntaxRule("", Text).pop)

  private val rules = RuleTokenizer(
    SyntaxState("root", code),
    // The rest of the line after `<<EOF` is ordinary code; the document starts on the next line
    SyntaxState("heredoc", code),
    SyntaxState(
      "subst",
      Seq(SyntaxRule("\\(", Punctuation).push("subst"), SyntaxRule("\\)", Variable).pop) ++
        caseStart ++ code
    ),
    SyntaxState(
      "substcase",
      caseStart ++ Seq(longerWord("esac"), SyntaxRule("esac", Keyword).pop) ++ code
    ),
    SyntaxState("casehead", caseHead),
    // `<<` in arithmetic is a shift, not a here-document
    SyntaxState(
      "arith",
      Seq(SyntaxRule("\\)\\)", Variable).pop) ++ variables ++ Seq(SyntaxRule("[^)$]+", Text))
    ),
    SyntaxState(
      "dquote",
      Seq(
        SyntaxRule("\"", String).pop,
        SyntaxRule("\\\\.", String),
        SyntaxRule("`", String).push("backtick")
      ) ++ variables ++ Seq(SyntaxRule("[^\"\\\\$`]+", String)),
      String
    ),
    SyntaxState("squote", Seq(SyntaxRule("'", String).pop, SyntaxRule("[^']+", String)), String),
    SyntaxState(
      "backtick",
      Seq(SyntaxRule("`", String).pop, SyntaxRule("\\\\.", String)) ++ variables ++
        Seq(SyntaxRule("[^`\\\\$]+", String)),
      String
    )
  )

  private val heredocPattern = heredoc.r

  private val tokenizer: Tokenizer =
    (line: String, state: LineState) =>
      val top = state.top
      if top.startsWith("heredoc:") || top.startsWith("heredoc-:") then
        val delimiter = top.substring(top.indexOf(':') + 1)
        val body      =
          if top.startsWith("heredoc-:") then
            line.dropWhile(_ == '\t')
          else
            line
        if body == delimiter then
          LineTokens(IndexedSeq(Token(line.length - body.length, line.length, Keyword)), state.pop)
        else
          LineTokens(
            if line.isEmpty then
              IndexedSeq.empty
            else
              IndexedSeq(Token(0, line.length, String))
            ,
            state
          )
      else
        val lt = rules.tokenizeLine(line, state)
        if !lt.endState.stack.contains("heredoc") then
          lt
        else
          // Only an operator the rules colored, not `<<x` inside a comment or a string
          val delimiters = lt.tokens.filter(_.kind == Keyword).map(t => (t.start, t.end)).toSet
          val opened     =
            heredocPattern
              .findAllMatchIn(line)
              .filter(m => delimiters((m.start(4), m.end(4))))
              .map { m =>
                val dash =
                  if m.group(1) == "<<-" then
                    "-"
                  else
                    ""
                s"heredoc${dash}:${m.group(4)}"
              }
              .toList
          lt.copy(endState = LineState(opened ++ lt.endState.stack.filterNot(_ == "heredoc")))
      end if

  val language: Language = Language(
    "shell",
    tokenizer,
    lineComment = Some("#"),
    closingPairs = Language.defaultClosingPairs('"', '\'', '`')
  )

end ShellSyntax
