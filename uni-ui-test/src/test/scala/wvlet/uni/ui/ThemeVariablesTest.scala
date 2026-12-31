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

import wvlet.uni.test.UniTest

class ThemeVariablesTest extends UniTest:

  /** The declarations of the block that starts with `selector` */
  private def declarations(selector: String): Seq[String] =
    val css   = UniUiCss.text
    val start = css.indexOf(s"${selector} {")
    (start >= 0) shouldBe true
    css.substring(css.indexOf('{', start) + 1, css.indexOf('}', start)).split(';').toSeq.map(_.trim)

  test("the system's dark mode and the explicit dark theme set the same variables, once each") {
    val system   = declarations(":root:not([data-theme='light'])")
    val explicit = declarations(":root[data-theme='dark']")
    explicit shouldBe system
    system.distinct shouldBe system
    system shouldContain "--uni-warning: #fbbf24"
  }

end ThemeVariablesTest
