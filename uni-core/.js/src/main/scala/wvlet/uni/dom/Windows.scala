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
package wvlet.uni.dom

import org.scalajs.dom
import wvlet.uni.rx.Cancelable

import scala.collection.mutable.ArrayBuffer
import scala.scalajs.js

/**
  * The page's window and the others the app renders into, such as those a Dock panel is detached
  * into. Global listeners use [[each]] to cover all of them, and code that asks what has focus,
  * with no node to start from, looks in the window focus last moved into.
  */
private[uni] object Windows:
  private class Watcher(val attach: dom.HTMLDocument => Cancelable):
    val attached = ArrayBuffer.empty[(dom.HTMLDocument, Cancelable)]

    def add(doc: dom.HTMLDocument): Unit = attached += doc -> attach(doc)

    def remove(doc: dom.HTMLDocument): Unit =
      val (gone, _) = attached.partition(_._1 eq doc)
      attached --= gone
      gone.foreach(_._2.cancel)

  private val documents = ArrayBuffer.empty[dom.HTMLDocument]
  private val watchers  = ArrayBuffer.empty[Watcher]
  // The document focus last moved into, among the page's and the added ones
  private var last: dom.HTMLDocument = dom.document

  private val onFocusIn: js.Function1[dom.Event, Unit] =
    e =>
      e.target match
        case AnyRealm.Node(n) =>
          last = AnyRealm.documentOf(n)
        case _ =>

  /** Adds a window's document until the result is canceled. */
  def add(doc: dom.HTMLDocument): Cancelable =
    if documents.isEmpty then
      dom.document.addEventListener("focusin", onFocusIn, useCapture = true)
    documents += doc
    doc.addEventListener("focusin", onFocusIn, useCapture = true)
    watchers.toList.foreach(_.add(doc))
    Cancelable { () =>
      if documents.exists(_ eq doc) then
        doc.removeEventListener("focusin", onFocusIn, useCapture = true)
        documents -= doc
        if last eq doc then
          last = dom.document
        if documents.isEmpty then
          dom.document.removeEventListener("focusin", onFocusIn, useCapture = true)
        watchers.toList.foreach(_.remove(doc))
    }

  /**
    * Runs `attach` for the page's document and for each added one, now and later. What it returns
    * is canceled when that window goes away, or with the result.
    */
  def each(attach: dom.HTMLDocument => Cancelable): Cancelable =
    val w = Watcher(attach)
    (dom.document +: documents.toList).foreach(w.add)
    watchers += w
    Cancelable { () =>
      watchers -= w
      w.attached.toList.foreach((doc, _) => w.remove(doc))
    }

  /**
    * Brings the page's window to the front when an added window has the focus. Browsers allow this
    * only shortly after the user pressed a key or clicked there. Returns the window that had the
    * focus, for [[returnTo]].
    */
  def raisePage(): Option[dom.Window] = documents
    .find(_.hasFocus())
    .flatMap(d => Option(d.defaultView))
    .map { focused =>
      val page = dom.window
      val name = page.name
      // Browsers ignore `focus()` from the page itself, but raise a window that another one opens by
      // its name
      page.name = pageName
      try
        val opened = focused.open("", pageName)
        if opened != null && (opened ne page) then
          opened.close()
      finally
        page.name = name
      focused
    }

  /**
    * Brings `window` back to the front once `overlay`, which [[raisePage]] was called for, closed.
    * The page stays in front when something else in it took the focus, such as a dialog opened by a
    * palette's command. Browsers ignore this until the user typed or clicked in the page; Escape
    * doesn't count.
    */
  def returnTo(window: dom.Window, overlay: Option[dom.Element]): Unit =
    // Later, as the command runs after its palette closes
    dom
      .window
      .setTimeout(
        () =>
          val active = dom.document.activeElement
          val free   =
            active == null || (active eq dom.document.body) || overlay.exists(_.contains(active))
          if free && !window.closed then
            window.focus()
        ,
        0
      )

  private val pageName = "uni-page"

  /** The document of the window focus is in: the page's, or a detached window's. */
  def focusedDocument: dom.HTMLDocument =
    if documents.isEmpty then
      dom.document
    else
      last

  /** The focused element in the window focus is in. */
  def activeElement: dom.Element = focusedDocument.activeElement

end Windows
