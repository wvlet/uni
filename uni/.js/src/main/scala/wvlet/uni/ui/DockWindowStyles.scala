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
package wvlet.uni.ui

import org.scalajs.dom
import wvlet.uni.rx.Cancelable

import scala.scalajs.js

/**
  * Keeps a copy of the stylesheets of `page` in `window`, after `anchor` in its `<head>`, until
  * canceled. It follows sheets added, changed, or removed in the page's `<head>` later, such as by
  * a module loaded on demand or by Vite's hot reload. Rules an app adds through the CSSOM
  * (`insertRule`) fire no event, so those don't reach the window.
  */
private[ui] class DockWindowStyles(
    page: dom.HTMLDocument,
    window: dom.HTMLDocument,
    anchor: dom.Element
) extends Cancelable:
  // Each sheet of the page with its copy, in page order
  private var copies = Seq.empty[(dom.Element, dom.Element)]

  // `inserted` are the nodes the page added since the last call. One that already has a copy was
  // moved, which loads it again in the page too, so it gets a new copy and the others stay
  private def sync(inserted: Seq[dom.Node]): Unit =
    val found           = page.querySelectorAll("style, link[rel=stylesheet]")
    val sheets          = (0 until found.length).map(found(_))
    val (kept, dropped) = copies.partition((s, _) =>
      sheets.exists(_ eq s) && !inserted.exists(_ eq s)
    )
    dropped.foreach(_._2.remove())
    var previous = anchor
    copies = sheets.map { s =>
      val copy =
        kept.find(_._1 eq s) match
          case Some((_, c)) =>
            DockWindowStyles.copyAttributes(s, c)
            if c.textContent != s.textContent then
              c.textContent = s.textContent
            c
          case None =>
            window.importNode(s, true).asInstanceOf[dom.Element]
      // Placing a sheet again would load it again
      if !(previous.nextElementSibling eq copy) then
        window.head.insertBefore(copy, previous.nextSibling)
      previous = copy
      s -> copy
    }

  private val observer = dom.MutationObserver((records, _) =>
    sync(records.toSeq.flatMap(r => (0 until r.addedNodes.length).map(r.addedNodes(_))))
  )

  sync(Nil)
  observer.observe(
    page.head,
    js.Dynamic
      .literal(childList = true, subtree = true, characterData = true, attributes = true)
      .asInstanceOf[dom.MutationObserverInit]
  )

  override def cancel: Unit = observer.disconnect()

end DockWindowStyles

private[ui] object DockWindowStyles:
  /** Gives `to` the attributes of `from`, and removes its others. */
  def copyAttributes(from: dom.Element, to: dom.Element): Unit =
    // Removed ones too: ColorScheme.System removes data-theme
    val stale = (0 until to.attributes.length)
      .map(to.attributes(_).name)
      .filterNot(from.hasAttribute)
    stale.foreach(to.removeAttribute)
    val as = from.attributes
    (0 until as.length).foreach { i =>
      // Setting an unchanged href would load the sheet again
      if to.getAttribute(as(i).name) != as(i).value then
        to.setAttribute(as(i).name, as(i).value)
    }

end DockWindowStyles
