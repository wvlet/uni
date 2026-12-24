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
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx

import java.util.concurrent.TimeUnit
import scala.language.implicitConversions
import scala.scalajs.js

/**
  * Runs components in a Dock panel detached into a real popup window. Its events are built from its
  * own constructors, as a user's keys and pointer would be.
  */
trait DetachedWindowSupport extends DomTestSupport:

  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  // `tabs`: the first one shows once the panel is back
  private def withDock(tabs: DockLayout, content: RxElement)(
      body: dom.Window => Rx[Unit]
  ): Rx[Unit] =
    val d = Dock(
      Rx.variable(tabs),
      label = "Dock",
      panels = Seq(DockPanel("a", title = "A", content = div("a")), DockPanel("p", "P", content))
    ).withDetach(true)
    mount(div(styleAttr -> "width: 600px; height: 400px; display: flex", d))
    d.detach("p") shouldBe true
    val w = d.windowOf("p").get
    body(w).map(_ => d.reattach("p"))

  /** Detaches a panel holding `content` and runs `body` with its window. */
  protected def detached(content: RxElement)(body: dom.Window => Rx[Unit]): Rx[Unit] =
    withDock(DockLayout.of("a", "p"), content)(body)

  /** As [[detached]], then runs `after` with the panel shown in the page again. */
  protected def detachedAndBack(content: RxElement)(
      body: dom.Window => Rx[Unit]
  )(after: => Rx[Unit]): Rx[Unit] = withDock(DockLayout.of("p", "a"), content)(body)
    .flatMap(_ => settle())
    .flatMap(_ => after)

  protected def event(w: dom.Window, kind: String, tpe: String, init: js.Object): dom.Event =
    val ctor = w.asInstanceOf[js.Dynamic].selectDynamic(kind)
    js.Dynamic.newInstance(ctor)(tpe, init).asInstanceOf[dom.Event]

  protected def keyDown(
      w: dom.Window,
      target: dom.EventTarget,
      key: String,
      altKey: Boolean = false,
      ctrlKey: Boolean = false,
      metaKey: Boolean = false,
      shiftKey: Boolean = false
  ): Boolean =
    val e = event(
      w,
      "KeyboardEvent",
      "keydown",
      js.Dynamic
        .literal(
          key = key,
          altKey = altKey,
          ctrlKey = ctrlKey,
          metaKey = metaKey,
          shiftKey = shiftKey,
          bubbles = true,
          cancelable = true
        )
    )
    target.dispatchEvent(e)

  protected def find(w: dom.Window, selector: String): dom.HTMLElement = w
    .document
    .querySelector(selector)
    .asInstanceOf[dom.HTMLElement]

  protected def exists(w: dom.Window, selector: String): Boolean =
    Option(find(w, selector)).isDefined

  /** Waits for a window's timer, frame, or observer, and fails rather than waiting forever. */
  protected def eventually(what: String, attempts: Int = 100)(cond: => Boolean): Rx[Unit] =
    if cond then
      Rx.single(())
    else if attempts == 0 then
      Rx.exception(AssertionError(s"${what} was not reported"))
    else
      Rx.delay(20, TimeUnit.MILLISECONDS).flatMap(_ => eventually(what, attempts - 1)(cond))

end DetachedWindowSupport
