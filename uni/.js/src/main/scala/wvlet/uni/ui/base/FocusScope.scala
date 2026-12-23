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
package wvlet.uni.ui.base

import org.scalajs.dom
import wvlet.uni.dom.{AnyRealm, Focus, Windows}

/**
  * Keeps Tab and Shift+Tab inside a container, for modal dialogs. Call [[FocusTrap.onKeyDown]] from
  * the container's `keydown` listener:
  *
  * {{{
  *   div(role -> "dialog", EventListenerBinding("keydown", e =>
  *     FocusTrap.onKeyDown(container, e.asInstanceOf[dom.KeyboardEvent])))
  * }}}
  */
object FocusTrap:

  /** Wrap Tab from the last focusable element to the first, and Shift+Tab the other way. */
  def onKeyDown(container: dom.Element, e: dom.KeyboardEvent): Unit =
    if e.key == "Tab" then
      val focusables = Focus.getFocusableElements(container)
      val active     = AnyRealm.activeElementOf(container)
      if focusables.isEmpty then
        // Nothing to move to: keep focus where it is
        e.preventDefault()
      else
        val i    = focusables.indexWhere(_ eq active)
        val next =
          if e.shiftKey && i <= 0 then
            focusables.lastOption
          else if !e.shiftKey && (i < 0 || i == focusables.size - 1) then
            focusables.headOption
          else
            None
        next.foreach {
          case AnyRealm.HTMLElement(el) =>
            e.preventDefault()
            el.focus()
          case _ =>
        }

  /**
    * Keep a Tab inside an enclosing modal dialog after an overlay inside it (a menu or a select's
    * list) closed on that Tab and returned focus to its trigger. The overlay lives at the end of
    * `<body>`, outside the dialog, so the dialog's own trap never saw the key.
    */
  def continueTab(e: dom.KeyboardEvent): Unit =
    Windows.activeElement match
      case AnyRealm.Element(el) =>
        Option(el.closest("[aria-modal='true'], .uni-dialog--inline")).foreach(onKeyDown(_, e))
      case _ =>

  /** The first focusable element in `container`, if any. */
  def first(container: dom.Element): Option[dom.HTMLElement] = Focus
    .getFocusableElements(container)
    .collectFirst { case AnyRealm.HTMLElement(el) =>
      el
    }

end FocusTrap

/**
  * Returns focus to where it was before an overlay opened. Create it when the overlay opens and
  * call [[restore]] as it closes, while its content is still in the document.
  *
  * Focus goes back only when it is inside the overlay or nowhere (on `<body>`), so closing an
  * overlay after the user clicked into another field doesn't steal focus from that field.
  *
  * When the element is gone, as when the overlay's action deleted the row that opened it, focus
  * moves onward: to the element now in its place, else the one before it (see [[FocusPlace]]). The
  * same happens when the element focus went back to is removed in the frame after the close, as
  * when an app writes `open := false` and then deletes the row.
  */
class FocusReturn:
  private val saved: Option[dom.HTMLElement] =
    Windows.activeElement match
      case AnyRealm.HTMLElement(el) if !(el eq AnyRealm.documentOf(el).body) =>
        Some(el)
      case _ =>
        None

  // Where the element sat, read before the overlay is in the document
  private val place: Option[FocusPlace] = saved.map(FocusPlace.of)

  /** The element that had focus when this was created. */
  def target: Option[dom.HTMLElement] = saved

  def restore(overlay: Option[dom.Element]): Unit =
    if FocusReturn.lost(overlay) then
      val outside = (e: dom.Element) => !overlay.exists(_.contains(e))
      val next    = saved.filter(_.isConnected).orElse(place.flatMap(_.resolve(outside)))
      next.foreach { el =>
        el.focus()
        FocusReturn.followOnward(el)
      }

end FocusReturn

private[ui] object FocusReturn:
  // Focus is inside the closing overlay, or nowhere
  private def lost(overlay: Option[dom.Element]): Boolean =
    // The overlay's own window, such as a detached Dock window
    lostIn(overlay.fold(Windows.focusedDocument)(AnyRealm.documentOf), overlay)

  private def lostIn(doc: dom.HTMLDocument, overlay: Option[dom.Element]): Boolean =
    val active = doc.activeElement
    active == null ||
    (active eq doc.body) || !active.isConnected || overlay.exists(_.contains(active))

  // Keeps going onward when `el` leaves before the next frame and focus falls to the page
  private def followOnward(el: dom.HTMLElement): Unit =
    val place                          = FocusPlace.of(el)
    var observer: dom.MutationObserver = null
    var timer                          = 0
    var frame                          = 0
    val doc                            = AnyRealm.documentOf(el)
    val win                            = AnyRealm.windowOf(el)
    def stop(): Unit                   =
      observer.disconnect()
      win.clearTimeout(timer)
      win.cancelAnimationFrame(frame)
    observer = dom.MutationObserver { (_, _) =>
      if !el.isConnected then
        stop()
        if lostIn(doc, None) then
          place.resolve(_ => true).foreach(_.focus())
    }
    observer.observe(
      doc.body,
      new dom.MutationObserverInit:
        childList = true
        subtree = true
    )
    frame = win.requestAnimationFrame(_ => stop())
    // Frames pause in a hidden tab
    timer = win.setTimeout(() => stop(), 100)

end FocusReturn

/**
  * Where a focusable element sits, in each of its ancestors. Recorded while the element is in the
  * document, so that once it is removed, [[FocusPlace.resolve]] can find what took its place, even
  * when its neighbors were rendered again along with it.
  */
private[ui] class FocusPlace(levels: Seq[FocusPlace.Level]):

  /**
    * The element now at this place, among those `allowed`: in the nearest ancestor still in the
    * document, the matching control of the row that took the place of the removed one, else the
    * next element, else the one before, else the ancestor itself when it can take focus. None when
    * nothing is left.
    */
  def resolve(allowed: dom.Element => Boolean): Option[dom.HTMLElement] = levels
    .iterator
    .filter(_.ancestor.isConnected)
    .map { level =>
      val a               = level.ancestor
      val all             = FocusPlace.focusables(a).filter(allowed)
      val shown           = all.filter(Visibility.isShown)
      val (before, after) = shown.splitAt(level.shownBefore)
      def inRow           = after
        .headOption
        .flatMap { first =>
          val row = FocusPlace.childHolding(a, first)
          // Hidden controls of a row keep their place, as they show only while it is hovered
          val (left, right) = all.filter(row.contains).splitAt(level.inRow)
          right.find(FocusPlace.usable).orElse(left.reverseIterator.find(FocusPlace.usable))
        }
      inRow
        .orElse(after.find(FocusPlace.usable))
        .orElse(before.reverseIterator.find(FocusPlace.usable))
        .orElse(
          a match
            case AnyRealm.HTMLElement(h)
                if h.hasAttribute("tabindex") && !(h eq AnyRealm.documentOf(h).body) =>
              Some(h)
            case _ =>
              None
        )
    }
    .collectFirst { case Some(h) =>
      h
    }

end FocusPlace

private[ui] object FocusPlace:
  /**
    * The place in one ancestor. Its child that holds the element is called the row.
    *
    * @param shownBefore
    *   how many focusable elements that show come before the row. Inert ones count, as the page is
    *   inert while a dialog is open and live again when the place is resolved.
    * @param inRow
    *   how many focusable elements, hidden ones too, come before the element in its row
    */
  case class Level(ancestor: dom.Element, shownBefore: Int, inRow: Int)

  private def focusables(container: dom.Element): Seq[dom.HTMLElement] = container
    .querySelectorAll(Focus.focusableSelector)
    .toSeq
    .collect { case AnyRealm.HTMLElement(h) =>
      h
    }

  private def usable(el: dom.HTMLElement): Boolean =
    Visibility.isShown(el) && el.closest("[inert]") == null

  private def parentOf(e: dom.Element): Option[dom.Element] =
    e.parentNode match
      case AnyRealm.Element(p) =>
        Some(p)
      case _ =>
        None

  private def ancestorsOf(e: dom.Element): Iterator[dom.Element] =
    Iterator.iterate(parentOf(e))(_.flatMap(parentOf)).takeWhile(_.isDefined).flatten

  // The child of `ancestor` that holds `e`
  private def childHolding(ancestor: dom.Element, e: dom.Element): dom.Element =
    (Iterator.single(e) ++ ancestorsOf(e)).takeWhile(_ ne ancestor).foldLeft(e)((_, c) => c)

  def of(el: dom.Element): FocusPlace =
    // One query for the whole page, then count the elements before `el` within each ancestor. Those
    // inside an ancestor are a suffix of `before`, so one backward scan counts them all
    val before =
      focusables(AnyRealm.documentOf(el).body)
        .takeWhile(f => (el.compareDocumentPosition(f) & dom.Node.DOCUMENT_POSITION_PRECEDING) != 0)
        // An ancestor that can take focus is not before `el`: it goes away with it, or stays
        .filterNot(_.contains(el))
        .toIndexedSeq
    var i = before.size
    FocusPlace(
      ancestorsOf(el)
        .map { a =>
          val inRow = before.size - i
          var shown = 0
          while i > 0 && a.contains(before(i - 1)) do
            i -= 1
            if Visibility.isShown(before(i)) then
              shown += 1
          Level(a, shown, inRow)
        }
        .toSeq
    )

end FocusPlace

/** Unique element ids for linking ARIA attributes (`aria-controls`, `aria-labelledby`). */
object Ids:
  private var count = 0

  def next(prefix: String): String =
    count += 1
    s"${prefix}-${count}"
