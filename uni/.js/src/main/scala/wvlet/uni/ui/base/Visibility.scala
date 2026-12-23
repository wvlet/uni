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
import wvlet.uni.dom.AnyRealm

import scala.scalajs.js

/** Whether CSS shows an element. */
private[ui] object Visibility:
  private val options = js.Dynamic.literal(visibilityProperty = true, checkVisibilityCSS = true)

  /**
    * False when `el`, or an element it is in, has `display: none`, or when `el` has `visibility:
    * hidden`. An element out of view still counts as shown.
    */
  def isShown(el: dom.Element): Boolean =
    val d             = el.asInstanceOf[js.Dynamic]
    def style         = AnyRealm.windowOf(el).getComputedStyle(el)
    val isBoxRendered =
      if js.typeOf(d.checkVisibility) == "function" then
        d.checkVisibility(options).asInstanceOf[Boolean]
      else
        el.getClientRects().length > 0 && style.visibility != "hidden"
    // An element with `display: contents` has no box, but its content shows
    isBoxRendered || (el.isConnected && style.display == "contents")

end Visibility
