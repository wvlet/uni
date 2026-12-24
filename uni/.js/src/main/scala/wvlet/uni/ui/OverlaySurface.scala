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
import wvlet.uni.dom.{AnyRealm, DomNode, DomRef, Portal, RxElement, Windows}
import wvlet.uni.rx.Cancelable
import wvlet.uni.ui.base.*

import scala.scalajs.js

/**
  * The open state of one overlay: renders `content`, and once it is in the document places it next
  * to the anchor (following it each frame while it moves), joins the [[Dismiss]] stack, makes the
  * page behind a modal [[ModalInert]], and moves focus into it. When `exit.open` turns false it
  * closes at once (leaves the stack and returns focus), then plays its [[ExitAnimation]] and calls
  * `exit.done` so [[Presence]] unmounts it. Each overlay component renders one inside
  * `OverlaySurface.portal` through `Presence`.
  *
  * @param anchor
  *   the rectangle to place the overlay next to; None leaves placement to CSS (dialogs, toasts)
  * @param inside
  *   the elements that count as inside the overlay for dismissal, given its root element: usually
  *   the root and the trigger
  * @param initialFocus
  *   the element to focus once the overlay is in the document; None keeps focus where it is
  * @param stacked
  *   whether the overlay joins the [[Dismiss]] stack; a tooltip doesn't, so Escape and outside
  *   presses keep going to the menu or dialog under it
  * @param inPlace
  *   rendered in place instead of at the end of `<body>`: a modal one blocks only the region its
  *   root covers (its offset parent), takes Escape only while focus is inside it, and lets outside
  *   presses go on to the overlays under it
  */
private[ui] class OverlaySurface(
    exit: Presence.Exit,
    content: RxElement,
    anchor: () => Option[Rect],
    inside: dom.HTMLElement => Seq[dom.Element],
    side: Side,
    align: Align,
    offset: Double,
    modal: Boolean,
    dismissOnOutside: Boolean,
    onDismiss: () => Unit,
    initialFocus: dom.HTMLElement => Option[dom.HTMLElement],
    returnFocus: Boolean,
    stacked: Boolean = true,
    inPlace: Boolean = false
) extends RxElement:
  private var root: Option[dom.HTMLElement]    = None
  private var cleanup: Cancelable              = Cancelable.empty
  private var focusReturn: Option[FocusReturn] = None
  // The detached window this overlay brought the page in front of
  private var raisedFrom: Option[dom.Window] = None
  private var unmounted                      = false
  private var closing                        = false
  private var watch: Cancelable              = Cancelable.empty
  private var exiting: Cancelable            = Cancelable.empty
  // Set while rendering, so an overlay closed before onMount can still play its exit
  private val rendered = DomRef[dom.HTMLElement]()

  // Runs as the overlay opens, while focus is still on the trigger
  override def beforeRender: Unit =
    if returnFocus then
      focusReturn = Some(FocusReturn())
    watch.cancel
    watch = exit
      .open
      .subscribe { o =>
        if !o then
          close()
      }

  // Closes at once, so focus and Escape move on while the exit animation still plays
  private def close(): Unit =
    if !closing && !unmounted then
      closing = true
      cleanup.cancel
      cleanup = Cancelable.empty
      restoreFocus()
      // Before onMount (closed in the frame it opened), the rendered element plays the exit
      root.orElse(rendered.current.filter(_.isConnected)) match
        case Some(el) =>
          exiting = ExitAnimation.run(el)(exit.done)
        case None =>
          // Never reached the document: nothing to animate
          exit.done()

  private def restoreFocus(): Unit =
    focusReturn.foreach(_.restore(root))
    focusReturn = None
    raisedFrom.foreach(Windows.returnTo(_, root))
    raisedFrom = None

  override def render: RxElement = content.add(rendered.binding)

  private def reposition(): Unit =
    for
      el <- root
      a  <- anchor()
    do
      // Layout offsets, not bounding boxes: an enter animation may be scaling the overlay
      def below(row: dom.HTMLElement): Double =
        row.offsetTop + row.offsetHeight - el.scrollTop - el.clientHeight
      val inView = highlighted(el).filter(below(_) <= 0)
      Anchored.applyTo(el, a, side, align, offset)
      // A list that got shorter keeps its top, so only its bottom rows can go out of view
      inView.map(below).filter(_ > 0).foreach(el.scrollTop += _)

  /** The row the keyboard is on: the active option of a listbox, or the focused menu item. */
  private def highlighted(el: dom.HTMLElement): Option[dom.HTMLElement] = Option(
    el.getAttribute("aria-activedescendant")
  ).flatMap(id => Option(AnyRealm.documentOf(el).getElementById(id)))
    .orElse(Option(AnyRealm.activeElementOf(el)))
    .collect {
      case AnyRealm.HTMLElement(row) if !(row eq el) && el.contains(row) =>
        row
    }

  // Places the overlay again whenever the anchor or the viewport moves: on scroll, on resize, or
  // during a CSS transition or layout shift that fires no event. Checked once per frame while open
  private def follow(el: dom.HTMLElement): Cancelable =
    // The overlay's own window: a detached Dock window has its own viewport and frames
    val win                                   = AnyRealm.windowOf(el)
    var last                                  = (anchor(), Rect.viewportOf(el))
    var frame                                 = 0
    var stopped                               = false
    lazy val tick: js.Function1[Double, Unit] =
      _ =>
        if !stopped then
          val now = (anchor(), Rect.viewportOf(el))
          if now != last then
            last = now
            reposition()
          frame = win.requestAnimationFrame(tick)
    frame = win.requestAnimationFrame(tick)
    Cancelable { () =>
      stopped = true
      win.cancelAnimationFrame(frame)
    }

  override def onMount(node: Any): Unit =
    node match
      // onMount fires a step after rendering: skip it when the overlay already closed
      case AnyRealm.HTMLElement(el) if !unmounted && !closing && el.isConnected =>
        root = Some(el)
        reposition()
        val layer =
          if stacked then
            Dismiss.push(
              DismissLayer(
                () => inside(el),
                modal = modal && !inPlace,
                dismissOnOutside = dismissOnOutside,
                onDismiss = onDismiss,
                escapeFromInside = modal && inPlace
              )
            )
          else
            Cancelable.empty
        val background =
          if modal && inPlace then
            // The positioned ancestor the backdrop covers; without one, only the dialog's parent,
            // so the page is never blocked
            val body   = AnyRealm.documentOf(el).body
            val region =
              el.offsetParent match
                case AnyRealm.Element(p) if !(p eq body) =>
                  Some(p)
                case _ =>
                  Option(el.parentElement).filterNot(_ eq body)
            region.fold(Cancelable.empty)(ModalInert.pushWithin(el, _))
          else if modal then
            ModalInert.push(el)
          else
            Cancelable.empty
        val placement =
          if anchor().isDefined then
            // Content that grows or shrinks (a filtered list) is placed again
            val resize = AnyRealm.resizeObserver(el, (_, _) => reposition())
            resize.observe(el)
            Cancelable.merge(follow(el), Cancelable(() => resize.disconnect()))
          else
            Cancelable.empty
        cleanup = Cancelable.merge(Seq(layer, background, placement))
        // Opened by a shortcut in a detached window, a dialog of the page may be behind that window
        if modal && !inPlace && (AnyRealm.documentOf(el) eq dom.document) then
          raisedFrom = Windows.raisePage()
        initialFocus(el).foreach(_.focus())
      case _ =>

  override def beforeUnmount: Unit =
    unmounted = true
    watch.cancel
    exiting.cancel
    cleanup.cancel
    cleanup = Cancelable.empty
    restoreFocus()
    root = None

end OverlaySurface

private[ui] object OverlaySurface:
  /**
    * Renders an overlay at the end of the `<body>` its trigger is in: the page's, or that of the
    * window a Dock panel was detached into.
    */
  def portal(trigger: DomRef[dom.Element])(content: DomNode): DomNode =
    trigger.current match
      case Some(t) =>
        Portal.toElement(AnyRealm.documentOf(t).body)(content)
      case None =>
        Portal.toBody(content)
