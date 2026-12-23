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
import wvlet.uni.dom.AnyRealm
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given

import scala.language.implicitConversions
import scala.scalajs.js

/**
  * Content that scrolls sideways without a native scrollbar. Where the browser draws scrollbars in
  * a strip of their own, that strip would add room below the content, as under the last row of a
  * [[DataTable]]. Instead, a thin thumb shows over the bottom edge while the pointer is on the
  * area, and dragging it scrolls. Trackpads, Shift with the wheel, and keyboard focus scroll it as
  * usual.
  *
  * {{{
  *   ScrollArea(DataTable(rows, key = _.id, columns = cols)(styleAttr += "width: max-content"))
  *   ScrollArea(notes).withVerticalScroll()(styleAttr += "max-height: 320px")
  * }}}
  *
  * It renders `div.uni-scroll-area`, which is as wide as its content up to its container, holding
  * the scrolled `div.uni-scroll-area__view` and a `div.uni-scroll-area__thumb` for each direction.
  * The thumbs are hidden from assistive technology, since the view scrolls by the usual means.
  */
class ScrollArea(content: DomNode, vertical: Boolean = false) extends RxElement:
  private var root: Option[dom.HTMLElement]      = None
  private var bars: Seq[ScrollArea.Bar]          = Nil
  private var resize: Option[dom.ResizeObserver] = None
  private var cleanup: () => Unit                = () => ()

  /**
    * Also scrolls up and down, with a thumb over the end edge. Bound the area with a `height` or a
    * `max-height`, or it grows to fit its content. Content that scrolls inside its own box, as a
    * [[VirtualList]] or a [[DataTable]] does, keeps its own vertical scrollbar.
    */
  def withVerticalScroll(): ScrollArea = ScrollArea(content, vertical = true)

  /** Scrolls sideways only (the default). */
  def noVerticalScroll(): ScrollArea = ScrollArea(content)

  private def child(parent: dom.Element, selector: String): Option[dom.HTMLElement] = Option(
    parent.querySelector(s":scope > ${selector}")
  ).collect { case AnyRealm.HTMLElement(e) =>
    e
  }

  private def update(): Unit = bars.foreach(_.update())

  override def onMount(node: Any): Unit =
    node match
      case AnyRealm.HTMLElement(el) =>
        root = Some(el)
        child(el, ".uni-scroll-area__view").foreach { view =>
          def bar(axis: ScrollArea.Axis, selector: String): Option[ScrollArea.Bar] =
            for
              track <- child(el, selector)
              thumb <- child(track, ".uni-scroll-area__thumb")
            yield ScrollArea.Bar(axis, el, view, track, thumb)
          bars =
            Seq(
              bar(ScrollArea.Axis.X, ".uni-scroll-area__bar:not(.uni-scroll-area__bar--vertical)"),
              bar(ScrollArea.Axis.Y, ".uni-scroll-area__bar--vertical")
            ).flatten
          val onScroll: js.Function1[dom.Event, Unit] = _ => update()
          view.addEventListener("scroll", onScroll)
          el.addEventListener("pointerenter", onScroll)
          bars.foreach(b => b.thumb.addEventListener("pointerdown", b.onDown))
          // The view or its content changing size (columns, a window resize) moves the thumbs
          val ro = AnyRealm.resizeObserver(view, (_, _) => update())
          ro.observe(view)
          Option(view.firstElementChild).foreach(ro.observe)
          resize = Some(ro)
          cleanup =
            () =>
              view.removeEventListener("scroll", onScroll)
              el.removeEventListener("pointerenter", onScroll)
              bars.foreach(b => b.thumb.removeEventListener("pointerdown", b.onDown))
          update()
        }
      case _ =>

  override def beforeUnmount: Unit =
    cleanup()
    cleanup = () => ()
    resize.foreach(_.disconnect())
    resize = None
    bars = Nil
    root = None

  private def bar(modifier: String): RxElement = div(
    cls        -> s"uni-scroll-area__bar${modifier}",
    ariaHidden -> "true",
    div(cls -> "uni-scroll-area__thumb", data("slot") -> "scroll-area-thumb")
  )

  override def render: RxElement = div(
    cls -> (
      if vertical then
        "uni-scroll-area uni-scroll-area--vertical"
      else
        "uni-scroll-area"
    ),
    data("slot") -> "scroll-area",
    div(cls -> "uni-scroll-area__view", data("slot") -> "scroll-area-view", content),
    bar(""),
    if vertical then
      bar(" uni-scroll-area__bar--vertical")
    else
      DomNode.empty
  )

end ScrollArea

object ScrollArea:
  /** The shortest thumb, in pixels, so a very wide content still has one to grab. */
  val minThumbWidth: Double = 24.0

  /**
    * The thumb's length and offset for a view `client` pixels wide over content `total` pixels
    * wide, scrolled to `left`; None when the content fits. The same holds for heights.
    *
    * @param track
    *   the length the thumb moves along, when it is shorter than the view
    */
  def thumb(
      client: Double,
      total: Double,
      left: Double,
      track: Option[Double] = None
  ): Option[(Double, Double)] =
    if total <= client + 1 then
      None
    else
      val room  = track.getOrElse(client)
      val width = math.min(room, math.max(minThumbWidth, room * client / total))
      val x     = (room - width) * math.min(1.0, math.max(0.0, left / (total - client)))
      Some((width, x))

  private enum Axis:
    case X,
      Y

  /** One thumb, on the bottom or the end edge. */
  private class Bar(
      axis: Axis,
      area: dom.HTMLElement,
      view: dom.HTMLElement,
      track: dom.HTMLElement,
      val thumb: dom.HTMLElement
  ):
    private def isX: Boolean = axis == Axis.X

    private def pick(x: Double, y: Double): Double =
      if isX then
        x
      else
        y

    private def client: Double   = pick(view.clientWidth, view.clientHeight)
    private def total: Double    = pick(view.scrollWidth, view.scrollHeight)
    private def offset: Double   = pick(view.scrollLeft, view.scrollTop)
    private def trackLen: Double = pick(track.clientWidth, track.clientHeight)

    // Size and place the thumb to match the part of the content in view
    def update(): Unit =
      ScrollArea.thumb(client, total, offset, Some(trackLen)) match
        case None =>
          thumb.style.display = "none"
        case Some((length, at)) =>
          thumb.style.display = "block"
          if isX then
            thumb.style.width = s"${length}px"
            thumb.style.transform = s"translateX(${at}px)"
          else
            thumb.style.height = s"${length}px"
            thumb.style.transform = s"translateY(${at}px)"

    val onDown: js.Function1[dom.PointerEvent, Unit] = e => drag(e)

    // Drag the thumb: content pixels per thumb pixel, also while the thumb is at its minimum length
    private def drag(e: dom.PointerEvent): Unit =
      e.preventDefault()
      val start       = pick(e.clientX, e.clientY)
      val startOffset = offset
      val length      = pick(thumb.offsetWidth, thumb.offsetHeight)
      val ratio       = (total - client) / math.max(1.0, trackLen - length)
      thumb.setPointerCapture(e.pointerId)
      area.setAttribute("data-dragging", "true")
      lazy val move: js.Function1[dom.PointerEvent, Unit] =
        m =>
          val to = startOffset + (pick(m.clientX, m.clientY) - start) * ratio
          if isX then
            view.scrollLeft = to
          else
            view.scrollTop = to
      lazy val up: js.Function1[dom.PointerEvent, Unit] =
        _ =>
          area.removeAttribute("data-dragging")
          thumb.removeEventListener("pointermove", move)
          thumb.removeEventListener("pointerup", up)
          thumb.removeEventListener("pointercancel", up)
      thumb.addEventListener("pointermove", move)
      thumb.addEventListener("pointerup", up)
      thumb.addEventListener("pointercancel", up)

    end drag

  end Bar

end ScrollArea
