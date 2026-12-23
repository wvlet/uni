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
package wvlet.uni.text.markdown

import MarkdownText.escapeHtml

import scala.collection.mutable

/**
  * Renders a [[MarkdownDocument]] to HTML in the same layout as the CommonMark reference renderer
  */
private[markdown] class HtmlRenderer(config: MarkdownConfig):
  private val out = StringBuilder()
  // The document's footnotes by key, and how many references to each are written
  private var footnotes = Map.empty[String, Footnote]
  private var ids       = Map.empty[(Int, Int), String]
  private val written   = mutable.Map.empty[String, Int].withDefaultValue(0)

  def render(doc: MarkdownDocument): String =
    out.clear()
    footnotes = doc.footnotes.map(f => Footnote.key(f.definition.label) -> f).toMap
    written.clear()
    ids = footnoteIds(doc.footnotes)
    doc.blocks.foreach(renderBlock(_, tight = false))
    renderFootnotes(doc.footnotes)
    out.result()

  // The layout, classes, and attributes of GitHub's own renderer, cmark-gfm
  private def renderFootnotes(notes: Seq[Footnote]): Unit =
    if notes.nonEmpty then
      cr()
      out.append("<section class=\"footnotes\" data-footnotes>\n<ol>\n")
      notes.foreach { f =>
        out.append(s"<li id=\"${idOf(f)}\">")
        cr()
        f.definition.blocks.lastOption match
          case Some(Block.Paragraph(last, _)) =>
            f.definition.blocks.init.foreach(renderBlock(_, tight = false))
            cr()
            out.append("<p>")
            renderInlines(last)
            out.append(" ")
            renderBackReferences(f)
            out.append("</p>")
          case _ =>
            f.definition.blocks.foreach(renderBlock(_, tight = false))
            cr()
            renderBackReferences(f)
        cr()
        out.append("</li>\n")
      }
      out.append("</ol>\n</section>\n")

  private def renderBackReferences(f: Footnote): Unit =
    for i <- 1 to f.references do
      val index =
        if i == 1 then
          s"${f.number}"
        else
          s"${f.number}-${i}"
      if i > 1 then
        out.append(" ")
      out.append(
        s"<a href=\"#${referenceId(
            f,
            i
          )}\" class=\"footnote-backref\" data-footnote-backref data-footnote-backref-idx=\"${index}\" aria-label=\"Back to reference ${index}\">\u21a9"
      )
      if i > 1 then
        out.append(s"<sup class=\"footnote-ref\">${i}</sup>")
      out.append("</a>")

  private def idOf(f: Footnote): String = ids(f.number -> 0)

  private def referenceId(f: Footnote, index: Int): String = ids(f.number -> index)

  /**
    * The id of each note (index 0) and of each reference to it (from 1). A second reference to `a`
    * is `fnref-a-2`, unless a note with the label `a-2` has that id.
    */
  private def footnoteIds(notes: Seq[Footnote]): Map[(Int, Int), String] =
    val out  = mutable.Map.empty[(Int, Int), String]
    val used = mutable.Set.empty[String]
    // A `%` in a label is not an escape
    def base(f: Footnote): String = escapeHtml(
      MarkdownText.normalizeUri(f.definition.label.replace("%", "%25"))
    )
    notes.foreach { f =>
      out(f.number -> 0) = s"fn-${base(f)}"
      out(f.number -> 1) = s"fnref-${base(f)}"
      used += s"fnref-${base(f)}"
    }
    for
      f <- notes
      i <- 2 to f.references
    do
      var id = s"fnref-${base(f)}-${i}"
      while !used.add(id) do
        id += "-x"
      out(f.number -> i) = id
    out.toMap

  /**
    * Start a new line unless the output already ends with one
    */
  private def cr(): Unit =
    if out.nonEmpty && out.last != '\n' then
      out.append('\n')

  private def renderBlock(b: Block, tight: Boolean): Unit =
    b match
      case Block.Paragraph(inlines, _) =>
        if tight then
          renderInlines(inlines)
        else
          cr()
          out.append("<p>")
          renderInlines(inlines)
          out.append("</p>")
          cr()
      case Block.Heading(level, inlines, _) =>
        cr()
        out.append(s"<h${level}>")
        renderInlines(inlines)
        out.append(s"</h${level}>")
        cr()
      case Block.BlockQuote(blocks, _) =>
        cr()
        out.append("<blockquote>")
        cr()
        blocks.foreach(renderBlock(_, tight = false))
        cr()
        out.append("</blockquote>")
        cr()
      case Block.ListBlock(ordered, start, isTight, items, _) =>
        val tag =
          if ordered then
            "ol"
          else
            "ul"
        cr()
        out.append(s"<${tag}")
        if ordered && start != 1 then
          out.append(s""" start="${start}"""")
        out.append(">")
        cr()
        items.foreach { item =>
          out.append("<li>")
          item
            .checked
            .foreach { checked =>
              out.append(
                if checked then
                  """<input checked="" disabled="" type="checkbox"> """
                else
                  """<input disabled="" type="checkbox"> """
              )
            }
          item.blocks.foreach(renderBlock(_, isTight))
          out.append("</li>")
          cr()
        }
        cr()
        out.append(s"</${tag}>")
        cr()
      case Block.CodeBlock(info, code, _, _) =>
        cr()
        out.append("<pre><code")
        val lang = info.takeWhile(c => c != ' ' && c != '\t')
        if lang.nonEmpty then
          out.append(s""" class="language-${escapeHtml(lang)}"""")
        out.append(">")
        out.append(escapeHtml(code))
        out.append("</code></pre>")
        cr()
      case Block.HtmlBlock(html, _) =>
        cr()
        if config.rawHtml then
          out.append(html)
        else
          out.append(escapeHtml(html))
        cr()
      case Block.ThematicBreak(_) =>
        cr()
        out.append("<hr />")
        cr()
      case Block.Table(header, alignments, rows, _) =>
        cr()
        out.append("<table>\n<thead>\n<tr>\n")
        header.zipWithIndex.foreach((cell, i) => renderCell("th", cell, alignments(i)))
        out.append("</tr>\n</thead>\n")
        if rows.nonEmpty then
          out.append("<tbody>\n")
          rows.foreach { row =>
            out.append("<tr>\n")
            row.zipWithIndex.foreach((cell, i) => renderCell("td", cell, alignments(i)))
            out.append("</tr>\n")
          }
          out.append("</tbody>\n")
        out.append("</table>")
        cr()
      case Block.FootnoteDefinition(_, _, _) =>

  private def renderCell(tag: String, cell: Seq[Inline], alignment: TableAlignment): Unit =
    val align =
      alignment match
        case TableAlignment.Default =>
          ""
        case a =>
          s""" align="${MarkdownText.asciiLower(a.toString)}""""
    out.append(s"<${tag}${align}>")
    renderInlines(cell)
    out.append(s"</${tag}>\n")

  private def renderInlines(inlines: Seq[Inline]): Unit = inlines.foreach {
    case Inline.Text(t, _) =>
      out.append(escapeHtml(t))
    case Inline.Code(c, _) =>
      out.append("<code>").append(escapeHtml(c)).append("</code>")
    case Inline.Emphasis(c, _) =>
      out.append("<em>")
      renderInlines(c)
      out.append("</em>")
    case Inline.Strong(c, _) =>
      out.append("<strong>")
      renderInlines(c)
      out.append("</strong>")
    case Inline.Strikethrough(c, _) =>
      out.append("<del>")
      renderInlines(c)
      out.append("</del>")
    case Inline.Link(dest, title, c, _) =>
      out.append("<a href=\"").append(escapeHtml(safeUrl(dest, image = false))).append('"')
      title
        .filter(_.nonEmpty)
        .foreach(t => out.append(" title=\"").append(escapeHtml(t)).append('"'))
      out.append(">")
      renderInlines(c)
      out.append("</a>")
    case Inline.Image(dest, title, alt, _) =>
      out.append("<img src=\"").append(escapeHtml(safeUrl(dest, image = true))).append('"')
      out.append(" alt=\"").append(escapeHtml(Inline.plainText(alt))).append('"')
      title
        .filter(_.nonEmpty)
        .foreach(t => out.append(" title=\"").append(escapeHtml(t)).append('"'))
      out.append(" />")
    case Inline.HtmlInline(html, _) =>
      if config.rawHtml then
        out.append(html)
      else
        out.append(escapeHtml(html))
    case Inline.SoftBreak(_) =>
      out.append('\n')
    case Inline.HardBreak(_) =>
      out.append("<br />\n")
    case Inline.FootnoteReference(label, _) =>
      val key = Footnote.key(label)
      footnotes.get(key) match
        case Some(f) =>
          written(key) += 1
          out.append(
            s"<sup class=\"footnote-ref\"><a href=\"#${idOf(f)}\" id=\"${referenceId(
                f,
                written(key)
              )}\" data-footnote-ref>${f.number}</a></sup>"
          )
        case None =>
          out.append(escapeHtml(s"[^${label}]"))
  }

  /**
    * Drop `javascript:`, `vbscript:`, `file:`, and non-image `data:` URLs unless raw HTML is
    * trusted
    */
  private def safeUrl(url: String, image: Boolean): String =
    if config.rawHtml then
      url
    else
      val lower  = MarkdownText.asciiLower(url.trim)
      val unsafe =
        lower.startsWith("javascript:") || lower.startsWith("vbscript:") ||
          lower.startsWith("file:") ||
          lower.startsWith("data:") && !(
            image &&
              Seq("data:image/png", "data:image/gif", "data:image/jpeg", "data:image/webp").exists(
                lower.startsWith
              )
          )
      if unsafe then
        ""
      else
        url

end HtmlRenderer
