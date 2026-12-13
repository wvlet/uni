/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.ui

import org.scalajs.dom
import wvlet.uni.rx.Cancelable
import wvlet.uni.text.markdown.Markdown
import wvlet.uni.text.syntax.{HoverInfo, Language, LanguageSupport, SyntaxHighlighter, TextRange}
import wvlet.uni.ui.base.{Anchored, Rect, Side}

/** The hover card of a [[CodeEditor]]: docs for the text under a resting pointer */
private[ui] class CodeHover(
    inputOf: () => dom.html.TextArea,
    cardOf: () => dom.HTMLElement,
    languageOf: () => Language,
    geometry: CodeGeometry
):
  import CodeHover.*

  // The pending timer, the request, and the range the open card describes
  private var hoverTimer: Int               = -1
  private var hideTimer: Int                = -1
  private var hoverRequest: Cancelable      = Cancelable.empty
  private var hoverRange: Option[TextRange] = None

  private def input: dom.html.TextArea = inputOf()
  private def card: dom.HTMLElement    = cardOf()
  private def support: LanguageSupport = languageOf().support

  def isOpen: Boolean = card != null && card.hasAttribute("data-state")

  def onPointerMove(e: dom.MouseEvent): Unit =
    if (support ne LanguageSupport.empty) && e.buttons == 0 then
      val x = e.clientX
      val y = e.clientY
      dom.window.clearTimeout(hoverTimer)
      val inRange = hoverRange.exists(r =>
        geometry.offsetAtPoint(x, y).exists(o => o >= r.start && o < r.end)
      )
      if inRange then
        clearHideTimer()
      else
        // The answer for the old position no longer applies
        hoverRequest.cancel
        hoverRequest = Cancelable.empty
        if isOpen && hideTimer < 0 then
          // A delay, so the pointer can move onto the card
          scheduleHide()
        hoverTimer = dom.window.setTimeout(() => hoverAt(x, y), hoverDelayMillis)

  private def hoverAt(x: Double, y: Double): Unit =
    if input != null then
      geometry.offsetAtPoint(x, y) match
        case None =>
          closeDocCard()
        case Some(offset) =>
          hoverRequest.cancel
          val v = input.value
          hoverRequest = support
            .hover(v, offset)
            .run {
              case Some(info) if input != null && input.value == v =>
                showDocs(info, offset)
              case _ =>
                closeDocCard()
            }

  /**
    * Color the fenced code blocks of rendered Markdown: the editor's own language, or a built-in
    * one, named by the fence
    */
  private def highlightCodeBlocks(el: dom.Element): Unit =
    val current = languageOf()
    val blocks  = el.querySelectorAll("pre > code[class^='language-']")
    (0 until blocks.length).foreach { i =>
      val code = blocks(i)
      val name = code.getAttribute("class").stripPrefix("language-").toLowerCase
      val lang =
        if name == current.name then
          Some(current)
        else
          Language.builtIn.get(name)
      lang.foreach(l =>
        code.innerHTML = SyntaxHighlighter.toHtml(code.textContent.stripSuffix("\n"), l)
      )
    }

  private def showDocs(info: HoverInfo, offset: Int): Unit =
    val range = info.range.getOrElse(TextRange(offset, offset + 1))
    geometry
      .caretBox(range.start)
      .foreach { b =>
        clearHideTimer()
        hoverRange = Some(range)
        card.innerHTML = Markdown.toHtml(info.markdown)
        highlightCodeBlocks(card)
        card.scrollTop = 0
        card.setAttribute("data-state", "open")
        val p = Anchored.place(
          b,
          card.offsetWidth,
          card.offsetHeight,
          Rect.viewport,
          Side.Top,
          offset = 4
        )
        card.style.left = s"${p.x}px"
        card.style.top = s"${p.y}px"
      }

  def scheduleHide(): Unit =
    dom.window.clearTimeout(hoverTimer)
    clearHideTimer()
    hideTimer = dom
      .window
      .setTimeout(
        () =>
          hideTimer = -1
          closeDocCard()
        ,
        hideDelayMillis
      )

  def clearHideTimer(): Unit =
    if hideTimer >= 0 then
      dom.window.clearTimeout(hideTimer)
      hideTimer = -1

  private def closeDocCard(): Unit =
    hoverRequest.cancel
    hoverRequest = Cancelable.empty
    hoverRange = None
    if card != null then
      card.removeAttribute("data-state")

  /** Close the card and drop a pending hover */
  def hide(): Unit =
    dom.window.clearTimeout(hoverTimer)
    clearHideTimer()
    closeDocCard()

end CodeHover

private[ui] object CodeHover:
  private val hoverDelayMillis = 300
  private val hideDelayMillis  = 200
