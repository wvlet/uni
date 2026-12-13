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

import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.{mount, DomTestSupport}
import wvlet.uni.rx.Rx

import scala.language.implicitConversions

class RawHtmlTest extends DomTestSupport:

  test("mounts every top-level node of the HTML") {
    val m = mount(div(RawHtml("""a<b>1</b>c<i>2</i>d<u>3</u>e""")))
    m.container.innerHTML shouldBe "<div>a<b>1</b>c<i>2</i>d<u>3</u>e</div>"
  }

  test("keeps sibling order around the HTML and replaces it when an Rx changes") {
    val html = Rx.variable("<b>1</b>x<i>2</i>")
    val m    = mount(div("[", html.map(h => RawHtml(h)), "]"))
    m.text shouldBe "[1x2]"
    html := "<u>3</u>y<s>4</s>z"
    m.text shouldBe "[3y4z]"
  }

end RawHtmlTest
