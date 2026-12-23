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

import scala.collection.mutable.ArrayBuffer

/**
  * XML and HTML. Tags, including their attributes, comments, and CDATA sections, span lines.
  *
  * HTML colors the text of `<script>` as JavaScript and of `<style>` as CSS. Their state is the
  * inner language's stack followed by `embed:script` (or `embed:style`) and the HTML stack, as in
  * `List("comment", "root", "embed:script", "root")`.
  */
private[syntax] object MarkupSyntax:
  private val markupComment = Some(BlockComment("<!--", "-->"))

  private val tagName = "[A-Za-z_:][A-Za-z0-9_.:-]*"

  private val attributes: Seq[SyntaxRule] = Seq(
    SyntaxRule(tagName, Property),
    // An unquoted value, as in `<input type=text>` or `<a href=/docs/>`
    SyntaxRule.groups("(=)(\\s*)([^\\s\"'=<>`]+)", Operator, Text, String),
    SyntaxRule("=", Operator),
    SyntaxRule("\"[^\"]*\"?", String),
    SyntaxRule("'[^']*'?", String)
  )

  private def content(openTags: Seq[SyntaxRule]): Seq[SyntaxRule] =
    Seq(
      SyntaxRule("<!--", Comment).push("comment"),
      SyntaxRule("<!\\[CDATA\\[", Keyword).push("cdata"),
      SyntaxRule(s"<\\?${tagName}", Tag).push("pi"),
      SyntaxRule("<![A-Za-z]+", Keyword).push("decl"),
      SyntaxRule(s"</${tagName}\\s*>?", Tag)
    ) ++ openTags ++
      Seq(
        SyntaxRule(s"<${tagName}", Tag).push("tag"),
        SyntaxRule("&(?:[A-Za-z][A-Za-z0-9]*|#[0-9]+|#[xX][0-9a-fA-F]+);", Constant),
        SyntaxRule("[^<&]+", Text)
      )

  private def tagState(name: String, close: SyntaxRule): SyntaxState = SyntaxState(
    name,
    Seq(SyntaxRule("/>", Tag).pop, close) ++ attributes
  )

  private val sharedStates: Seq[SyntaxState] = Seq(
    tagState("tag", SyntaxRule(">", Tag).pop),
    SyntaxState("pi", Seq(SyntaxRule("\\?>", Tag).pop) ++ attributes),
    SyntaxState(
      "decl",
      Seq(SyntaxRule(">", Keyword).pop, SyntaxRule("\"[^\"]*\"?|'[^']*'?", String)),
      Keyword
    ),
    SyntaxState(
      "comment",
      Seq(SyntaxRule("-->", Comment).pop, SyntaxRule("[^-]+", Comment)),
      Comment
    ),
    SyntaxState(
      "cdata",
      Seq(SyntaxRule("\\]\\]>", Keyword).pop, SyntaxRule("[^\\]]+", String)),
      String
    )
  )

  val xml: Language = Language(
    "xml",
    RuleTokenizer(Seq(SyntaxState("root", content(Seq.empty))) ++ sharedStates*),
    closingPairs = Language.defaultClosingPairs('"'),
    blockComment = markupComment
  )

  // `<script>` and `<style>`: their `>` enters the embedded language
  private val embeds: Map[String, () => Language] = Map(
    "script" -> (() => Language.javascript),
    "style"  -> (() => Language.css)
  )

  private val embed = "embed:"

  // `<script>`, or `<script` and its attributes; not `<scripts>`. Tag names are case-insensitive.
  private def openEmbed(e: String): Seq[SyntaxRule] =
    val open = s"<(?:${e}|${e.toUpperCase}|${e.capitalize})"
    Seq(
      SyntaxRule(s"${open}>", Tag).push(s"${embed}${e}"),
      SyntaxRule.groups(s"(${open})(\\s+|$$)", Tag, Text).push(s"${e}tag")
    )

  private val htmlRules = RuleTokenizer(
    Seq(SyntaxState("root", content(embeds.keys.toSeq.sorted.flatMap(openEmbed)))) ++
      sharedStates ++
      embeds.keys.map(e => tagState(s"${e}tag", SyntaxRule(">", Tag).switchTo(s"${embed}${e}"))) ++
      // The rules stop at an embedded language's text; the tokenizer below colors it
      embeds.keys.map(e => SyntaxState(s"${embed}${e}", Seq(SyntaxRule(".+", Text))))*
  )

  // Not `toLowerCase`, which depends on the locale and can change the string's length
  private def indexOfIgnoreCase(line: String, s: String, from: Int): Int =
    val last = line.length - s.length
    var i    = from
    while i <= last && !line.regionMatches(true, i, s, 0, s.length) do
      i += 1
    if i <= last then
      i
    else
      -1

  private object HtmlTokenizer extends Tokenizer:
    override private[uni] def embeddedLanguage(state: LineState): Option[Language] = state
      .stack
      .find(_.startsWith(embed))
      .map(frame => embeds(frame.stripPrefix(embed))())

    override def tokenizeLine(line: String, state: LineState): LineTokens =
      val tokens                                             = ArrayBuffer.empty[Token]
      def addShifted(ts: Iterable[Token], offset: Int): Unit = ts.foreach { t =>
        tokens += t.copy(start = t.start + offset, end = t.end + offset)
      }
      var current = state
      var start   = 0
      var done    = false
      while !done do
        val frame = current.stack.indexWhere(_.startsWith(embed))
        if frame >= 0 then
          // Inside `<script>` or `<style>`: color up to the closing tag with the inner language
          val kind  = current.stack(frame).stripPrefix(embed)
          val inner = LineState(current.stack.take(frame))
          val close = indexOfIgnoreCase(line, s"</${kind}", start)
          val end   =
            if close < 0 then
              line.length
            else
              close
          val lt = embeds(kind)().tokenizer.tokenizeLine(line.substring(start, end), inner)
          addShifted(lt.tokens, start)
          if close < 0 then
            current = LineState(lt.endState.stack ++ current.stack.drop(frame))
            done = true
          else
            current = LineState(current.stack.drop(frame + 1))
            start = close
        else
          val rest = line.substring(start)
          val lt   = htmlRules.tokenizeLine(rest, current)
          if !lt.endState.top.startsWith(embed) then
            addShifted(lt.tokens, start)
            current = lt.endState
            done = true
          else
            // The rules entered `<script>` or `<style>` after the last tag token
            val cut = lt.tokens.lastIndexWhere(_.kind == Tag)
            val at  = lt.tokens(cut).end
            addShifted(lt.tokens.take(cut + 1), start)
            current = LineState(LineState.initial.stack ++ lt.endState.stack)
            start += at
        end if
      end while
      LineTokens(tokens.toIndexedSeq, current)

    end tokenizeLine

  end HtmlTokenizer

  val html: Language = Language(
    "html",
    HtmlTokenizer,
    closingPairs = Language.defaultClosingPairs('"'),
    blockComment = markupComment
  )

end MarkupSyntax
