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

/**
  * Renders source text as HTML with each token in a `<span class="uni-code-<kind>">`, the classes
  * that uni-ui's `CodeEditor` and its CSS use. Text tokens stay unwrapped.
  *
  * {{{
  *   val html = SyntaxHighlighter.toHtml("select 1", Language.sql)
  *   // <span class="uni-code-keyword">select</span> <span class="uni-code-number">1</span>
  * }}}
  */
object SyntaxHighlighter:
  /** Highlight `text`, keeping its line breaks */
  def toHtml(text: String, language: Language): String =
    val lines  = text.split("\n", -1)
    val tokens = language.tokenizer.tokenizeAll(text)
    lines.indices.map(i => lineHtml(lines(i), tokens(i))).mkString("\n")

  /** One line as HTML, given its tokens */
  def lineHtml(line: String, tokens: IndexedSeq[Token]): String =
    val b   = StringBuilder()
    var pos = 0
    tokens.foreach { t =>
      if t.start > pos then
        escape(b, line, pos, t.start)
      if t.kind == TokenKind.Text then
        escape(b, line, t.start, t.end)
      else
        b.append("<span class=\"uni-code-").append(t.kind.cssName).append("\">")
        escape(b, line, t.start, t.end)
        b.append("</span>")
      pos = t.end
    }
    if pos < line.length then
      escape(b, line, pos, line.length)
    b.result()

  private def escape(b: StringBuilder, s: String, from: Int, until: Int): Unit =
    var i = from
    while i < until do
      s.charAt(i) match
        case '<' =>
          b.append("&lt;")
        case '>' =>
          b.append("&gt;")
        case '&' =>
          b.append("&amp;")
        case '"' =>
          b.append("&quot;")
        case c =>
          b.append(c)
      i += 1

end SyntaxHighlighter
