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
        SyntaxRule("[ ]{0,3}(?:(?:-[ ]*){3,}|(?:\\*[ ]*){3,}|(?:_[ ]*){3,})$", Punctuation),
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
    SyntaxRule("``(?:[^`]|`[^`])*``|`[^`]+`", String),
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
    SyntaxRule("\\*\\*(?:[^*]|\\*[^*])+\\*\\*|__(?:[^_]|_[^_])+__", Keyword),
    SyntaxRule("\\*[^*\\s](?:[^*]*[^*\\s])?\\*|_[^_\\s](?:[^_]*[^_\\s])?_", Variable),
    // A word with inner underscores, such as snake_case, is not emphasis
    SyntaxRule("[A-Za-z0-9]+(?:_+[A-Za-z0-9]+)*", Text),
    SyntaxRule("\\|", Punctuation)
  )

  val language: Language = Language(
    "markdown",
    LineScopedTokenizer(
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
    ),
    closingPairs = Language.defaultClosingPairs('`')
  )

end MarkdownSyntax
