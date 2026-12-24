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
  * Markdown. The `root` state sees only the start of a line, for headings, lists, and fences; the
  * rest of the line is in the `inline` state, which ends with the line.
  *
  * A fence whose info string names a built-in language colors its code with that language. Its
  * state is the inner language's stack followed by `embed:<fence>:<language>` and `root`, as in
  * `List("comment", "root", "embed:```:scala", "root")`. The fence keeps its indentation, which the
  * code lines drop.
  */
private[syntax] object MarkdownSyntax:
  // A backtick fence's info string has no backticks, so ```x``` on a line is inline code
  private def fence(marker: String, info: String, state: String): Seq[SyntaxRule] = Seq(
    SyntaxRule
      .groups(
        s"([ ]{0,3})(${marker}{3,})(\\s*)([^\\s`]*)(${info})$$",
        Text,
        Punctuation,
        Text,
        Type,
        Text
      )
      .push(state)
  )

  private def fenced(marker: String): Seq[SyntaxRule] = Seq(
    SyntaxRule(s"[ ]{0,3}${marker}{3,}\\s*$$", Punctuation).pop,
    SyntaxRule(".+", String)
  )

  private val lineStart: Seq[SyntaxRule] =
    fence("`", "[^`]*", "fence") ++ fence("~", ".*", "tildefence") ++
      Seq(
        SyntaxRule("[ ]{0,3}#{1,6}(?:\\s.*)?$", Keyword),
        SyntaxRule(
          s"[ ]{0,3}(?:(?:-[ ]*)${Loops.atLeast(3)}|(?:\\*[ ]*)${Loops.atLeast(3)}|(?:_[ ]*)${Loops
              .atLeast(3)})$$",
          Punctuation
        ),
        SyntaxRule("[ ]{0,3}=+\\s*$", Keyword),
        SyntaxRule("[ ]{0,3}>.*", Comment),
        SyntaxRule("[ ]{0,3}<!--", Comment).switchTo("htmlcomment"),
        SyntaxRule
          .groups(
            "([ ]{0,3})(\\[[^\\]]+\\])(:)(\\s*)(\\S*)",
            Text,
            Property,
            Punctuation,
            Text,
            Tag
          )
          .switchTo("inline"),
        SyntaxRule
          .groups("(\\s*)([-*+]|[0-9]{1,9}[.)])(\\s+|$)", Text, Punctuation, Text)
          .switchTo("inline"),
        SyntaxRule("", Text).switchTo("inline")
      )

  private val inline: Seq[SyntaxRule] = Seq(
    SyntaxRule("\\\\.", Text),
    SyntaxRule(s"``(?:[^`]|`[^`])${Loops.any}``|`[^`]+`", String),
    SyntaxRule("<!--.*?-->", Comment),
    SyntaxRule("<(?:https?|mailto|ftp):[^>\\s]*>", Tag),
    SyntaxRule("</?[A-Za-z][A-Za-z0-9-]*(?:\\s[^<>]*)?/?>", Tag),
    SyntaxRule.groups(
      "(!?\\[)([^\\]]*)(\\]\\()([^)\\s]*)((?:\\s+\"[^\"]*\")?\\))",
      Punctuation,
      String,
      Punctuation,
      Tag,
      Punctuation
    ),
    SyntaxRule(
      s"\\*\\*(?:[^*]|\\*[^*])${Loops.some}\\*\\*|__(?:[^_]|_[^_])${Loops.some}__",
      Keyword
    ),
    SyntaxRule("\\*[^*\\s](?:[^*]*[^*\\s])?\\*|_[^_\\s](?:[^_]*[^_\\s])?_", Variable),
    // A word with inner underscores, such as snake_case, is not emphasis
    SyntaxRule(s"[A-Za-z0-9]+(?:_+[A-Za-z0-9]+)${Loops.any}", Text),
    SyntaxRule("\\|", Punctuation)
  )

  private val rules: Tokenizer = LineScopedTokenizer(
    RuleTokenizer(
      SyntaxState("root", lineStart),
      SyntaxState("inline", inline),
      SyntaxState("fence", fenced("`"), String),
      SyntaxState("tildefence", fenced("~"), String),
      SyntaxState(
        "htmlcomment",
        Seq(SyntaxRule("-->", Comment).switchTo("inline"), SyntaxRule("[^-]+", Comment)),
        Comment
      )
    ),
    Set("inline")
  )

  private val fenceStates = Set("fence", "tildefence")
  private val embed       = "embed:"

  private def embedded(state: LineState): Option[(String, Language, LineState)] =
    val stack = state.stack
    if stack.length < 3 || !stack(stack.length - 2).startsWith(embed) then
      None
    else
      val frame = stack(stack.length - 2).stripPrefix(embed)
      val sep   = frame.indexOf(':')
      Language
        .builtIn
        .get(frame.substring(sep + 1))
        .map(lang => (frame.substring(0, sep), lang, LineState(stack.dropRight(2))))

  // CommonMark: up to 3 spaces, then at least as many of the opening fence's character
  private def closes(line: String, indentedFence: String): Boolean =
    val fence = indentedFence.trim
    val body  = line.dropWhile(_ == ' ')
    val marks = body.takeWhile(_ == fence.head)
    line.length - body.length <= 3 && marks.length >= fence.length &&
    body.drop(marks.length).isBlank

  private val tokenizer: Tokenizer =
    (line: String, state: LineState) =>
      embedded(state) match
        case Some((fence, _, _)) if closes(line, fence) =>
          LineTokens(IndexedSeq(Token(0, line.length, Punctuation)), LineState.initial)
        case Some((fence, lang, inner)) =>
          // CommonMark: a code line drops as many spaces as its fence is indented by
          val indent = fence.takeWhile(_ == ' ').length.min(line.takeWhile(_ == ' ').length)
          val lt     = lang.tokenizer.tokenizeLine(line.substring(indent), inner)
          val tokens =
            if indent == 0 then
              lt.tokens
            else
              Token(0, indent, Text) +:
                lt.tokens.map(t => t.copy(start = t.start + indent, end = t.end + indent))
          LineTokens(tokens, LineState(lt.endState.stack ++ state.stack.takeRight(2)))
        case None =>
          val lt = rules.tokenizeLine(line, state)
          if fenceStates(state.top) || !fenceStates(lt.endState.top) then
            lt
          else
            // The fence rule colors the fence as Punctuation and the info word as Type
            def part(kind: TokenKind) = lt
              .tokens
              .find(_.kind == kind)
              .map(t => line.substring(t.start, t.end))
            val indent = line.takeWhile(_ == ' ')
            (
              part(Punctuation).map(indent + _),
              part(Type).flatMap(w => Language.builtIn.get(w.toLowerCase))
            ) match
              case (Some(fence), Some(lang)) =>
                lt.copy(endState =
                  LineState(
                    LineState.initial.stack ++
                      List(s"${embed}${fence}:${lang.name}", LineState.root)
                  )
                )
              case _ =>
                lt

  val language: Language = Language(
    "markdown",
    tokenizer,
    closingPairs = Language.defaultClosingPairs('`')
  )

end MarkdownSyntax
