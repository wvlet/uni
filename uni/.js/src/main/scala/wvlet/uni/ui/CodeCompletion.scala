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
import wvlet.uni.text.syntax.{CompletionItem, LanguageSupport, TokenKind}
import wvlet.uni.ui.base.{Anchored, Rect, Side}

import scala.scalajs.js

/**
  * The completion list of a [[CodeEditor]]: a session from a request until the caret leaves the
  * word, the list's keys, and the item it inserts
  *
  * @param id
  *   the list element's id, for `aria-controls`
  * @param replace
  *   replaces a range as one undo step, then puts the caret at the given offset
  */
private[ui] class CodeCompletion(
    id: String,
    inputOf: () => dom.html.TextArea,
    elOf: () => dom.HTMLElement,
    supportOf: () => LanguageSupport,
    readOnly: () => Boolean,
    insideToken: (Int, TokenKind) => Boolean,
    replace: (Int, Int, String, Int) => Unit,
    caretBox: Int => Option[Rect],
    suggestWhileTyping: () => Boolean
):
  // The session: open from `completionStart` (the word start) until it closes
  private var completionOpen                       = false
  private var completionStart                      = 0
  private var completionItems: Seq[CompletionItem] = Seq.empty
  private var shownItems: Seq[CompletionItem]      = Seq.empty
  private var activeItem                           = 0
  private var completionRequest: Cancelable        = Cancelable.empty
  private var shownWord: String                    = null
  private var shownText: String                    = null
  private var completionAnchor: Option[Rect]       = None
  // Set while an accepted item goes in, so its input doesn't reopen the list
  private var inserting = false
  // A pending open while typing, and the word whose list Esc closed, by its start and text then
  private var suggestTimer = -1
  private var dismissed    = (-1, "")

  private def input: dom.html.TextArea = inputOf()
  private def el: dom.HTMLElement      = elOf()
  private def support: LanguageSupport = supportOf()

  /** The text or the page scrolled: measure the word again */
  def moved(): Unit =
    if visible then
      completionAnchor = caretBox(completionStart)
      place()

  def visible: Boolean = completionOpen && shownItems.nonEmpty

  /**
    * Esc, another non-text key, or an input method's key during the pause drops the pending open.
    * Call before the editor skips composing keys.
    */
  def keyDown(e: dom.KeyboardEvent): Unit =
    if e.key.length != 1 || e.ctrlKey || e.metaKey || e.altKey then
      dom.window.clearTimeout(suggestTimer)

  /** The keys an open list takes; true when the key was handled */
  def key(e: dom.KeyboardEvent): Boolean =
    if !visible || e.ctrlKey || e.metaKey || e.altKey || e.shiftKey then
      false
    else
      e.key match
        case "ArrowDown" =>
          setActive((activeItem + 1) % shownItems.size)
          true
        case "ArrowUp" =>
          setActive((activeItem - 1 + shownItems.size) % shownItems.size)
          true
        case "Enter" | "Tab" =>
          accept(activeItem)
          true
        case "Escape" =>
          dismissed =
            (completionStart, input.value.substring(completionStart, input.selectionStart))
          close()
          true
        case _ =>
          false

  /** Ask the language for items at the caret, and open the list on its answer */
  def request(): Unit =
    if input != null then
      val v     = input.value
      val caret = input.selectionStart
      close()
      completionOpen = true
      completionStart = wordStart(v, caret)
      // Closing cancelled the previous request, so a slow answer can't replace this list
      completionRequest = support
        .complete(v, caret)
        .run { items =>
          if completionOpen then
            completionItems = items
            shownWord = null
            // The text may have changed while the answer was pending
            followCaret()
        }

  def onInput(e: dom.Event): Unit =
    if !inserting && input != null && !readOnly() then
      val ev      = e.asInstanceOf[js.Dynamic]
      val typed   = ev.inputType.asInstanceOf[js.UndefOr[String]].toOption.contains("insertText")
      val data    = ev.data.asInstanceOf[js.UndefOr[String | Null]].toOption.orNull
      val caret   = input.selectionStart
      val trigger =
        typed && data != null && data.length == 1 && caret > 0 &&
          input.value.charAt(caret - 1) == data.charAt(0) &&
          support.triggerCharacters.contains(data.charAt(0))
      if trigger then
        request()
      else
        followCaret()
        if typed && !completionOpen then
          suggestSoon()

  /** Narrow the list to the word the caret is in, or close it once the caret leaves that word */
  def followCaret(): Unit =
    if completionOpen && input != null then
      val v     = input.value
      val caret = input.selectionStart
      // Leaving the word, or moving back to its start without an edit, closes the list, as in
      // Monaco; Backspace to the start and a list opened on an empty word keep it
      val backToStart =
        caret == completionStart && shownWord != null && shownWord.nonEmpty && v == shownText
      val inWord =
        input.selectionEnd == caret && caret >= completionStart && caret <= v.length &&
          !backToStart &&
          (completionStart until caret).forall(i => isWordChar(v.charAt(i)))
      if inWord then
        refilter()
      else
        close()

  private def refilter(): Unit =
    val word = input.value.substring(completionStart, input.selectionStart)
    shownText = input.value
    if word != shownWord then
      shownWord = word
      val items = CompletionItem.filter(completionItems, word).take(CodeCompletion.maxItems)
      shownItems = SuggestWhileTyping.unlessTyped(items, word)
      activeItem = 0
      render()

  private def render(): Unit =
    if el != null then
      el.innerHTML = ""
      if shownItems.isEmpty then
        // Hidden, not closed: Backspace can bring matches back
        el.removeAttribute("data-state")
        input.removeAttribute("aria-activedescendant")
        input.removeAttribute("aria-controls")
      else
        val doc = dom.document
        shownItems
          .zipWithIndex
          .foreach { (item, i) =>
            val row = doc.createElement("div")
            row.setAttribute("class", "uni-code-completion-item")
            row.id = s"${id}-${i}"
            row.setAttribute("role", "option")
            row.setAttribute("data-index", i.toString)
            val kind = doc.createElement("span")
            kind.setAttribute(
              "class",
              s"uni-code-completion-kind uni-code-completion-kind--${item.kind.cssName}"
            )
            kind.setAttribute("title", item.kind.toString)
            kind.textContent = item.kind.tag
            row.appendChild(kind)
            val name = doc.createElement("span")
            name.setAttribute("class", "uni-code-completion-label")
            name.textContent = item.label
            row.appendChild(name)
            if item.detail.nonEmpty then
              val detail = doc.createElement("span")
              detail.setAttribute("class", "uni-code-completion-detail")
              detail.textContent = item.detail
              row.appendChild(detail)
            el.appendChild(row)
          }
        val wasOpen = el.hasAttribute("data-state")
        el.setAttribute("data-state", "open")
        input.setAttribute("aria-controls", id)
        setActive(activeItem)
        if !wasOpen then
          completionAnchor = caretBox(completionStart)
        place()
      end if

  private def setActive(i: Int): Unit =
    val rows = el.children
    if activeItem < rows.length then
      rows(activeItem).removeAttribute("data-active")
      rows(activeItem).setAttribute("aria-selected", "false")
    activeItem = i
    if i < rows.length then
      val row = rows(i).asInstanceOf[dom.HTMLElement]
      row.setAttribute("data-active", "true")
      row.setAttribute("aria-selected", "true")
      input.setAttribute("aria-activedescendant", row.id)
      if row.offsetTop < el.scrollTop then
        el.scrollTop = row.offsetTop
      else if row.offsetTop + row.offsetHeight > el.scrollTop + el.clientHeight then
        el.scrollTop = row.offsetTop + row.offsetHeight - el.clientHeight

  /** Put the list under the word start, or above it when there is no room below */
  private def place(): Unit =
    if visible then
      completionAnchor match
        case Some(b) =>
          val view = input.getBoundingClientRect()
          if b.bottom <= view.top || b.y >= view.bottom then
            // The word scrolled out of the text area
            close()
          else
            val p = Anchored.place(
              b,
              el.offsetWidth,
              el.offsetHeight,
              Rect.viewport,
              Side.Bottom,
              offset = 2
            )
            el.style.left = s"${p.x}px"
            el.style.top = s"${p.y}px"
        case None =>
          close()

  private def accept(i: Int): Unit = shownItems
    .lift(i)
    .foreach { item =>
      val caret          = input.selectionStart
      val start          = completionStart
      val (insert, back) = CompletionItem.expandSnippet(item.textToInsert)
      close()
      inserting = true
      try replace(start, caret, insert, start + back)
      finally inserting = false
    }

  def onClick(e: dom.Event): Unit =
    e.target match
      case target: dom.Element =>
        val row = target.closest(".uni-code-completion-item")
        if row != null then
          row.getAttribute("data-index").toIntOption.foreach(accept)
      case _ =>
        ()

  /** A click in the text closes the list, as in Monaco, and drops a pending open */
  def pointerDown(): Unit = close()

  /** Open the list after a pause when the caret still ends a word outside strings and comments */
  private def suggestSoon(): Unit =
    def ready: Boolean =
      val caret = input.selectionStart
      suggestWhileTyping() &&
      (support ne LanguageSupport.empty) && support.suggestWhileTyping && !completionOpen &&
      input.selectionEnd == caret && dom.document.activeElement == input &&
      SuggestWhileTyping.wordAt(input.value, caret).exists(!inDismissedWord(_, caret)) &&
      !insideToken(caret, TokenKind.String) && !insideToken(caret, TokenKind.Comment)
    dom.window.clearTimeout(suggestTimer)
    if ready then
      suggestTimer = dom
        .window
        .setTimeout(
          () =>
            if ready then
              request(),
          SuggestWhileTyping.delayMillis
        )

  private def inDismissedWord(start: Int, caret: Int): Boolean =
    start == dismissed._1 && input.value.substring(start, caret).startsWith(dismissed._2)

  def close(): Unit =
    dom.window.clearTimeout(suggestTimer)
    completionOpen = false
    completionRequest.cancel
    completionRequest = Cancelable.empty
    completionItems = Seq.empty
    shownItems = Seq.empty
    shownWord = null
    completionAnchor = None
    if el != null then
      el.removeAttribute("data-state")
      el.innerHTML = ""
    if input != null then
      input.removeAttribute("aria-activedescendant")
      input.removeAttribute("aria-controls")

end CodeCompletion

private[ui] object CodeCompletion:
  private val maxItems = 100

  /**
    * Ctrl-Space (a literal Ctrl, also on macOS), or Alt-Esc, since macOS takes Ctrl-Space for
    * switching input sources by default
    */
  def isShortcut(e: dom.KeyboardEvent): Boolean =
    val ctrlSpace =
      e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey && (e.key == " " || e.code == "Space")
    val altEsc = e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey && e.key == "Escape"
    ctrlSpace || altEsc

end CodeCompletion
