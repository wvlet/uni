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
package wvlet.uni.test.spi

/**
  * Test name patterns, given as `testOnly MyTest -- <pattern>`.
  *
  * A pattern matches anywhere in a test name, and `*` stands for any text. ` / ` separates nesting
  * levels: `outer / inner` selects the tests matching `inner` inside the tests matching `outer`.
  */
private[test] object TestNamePattern:
  private val levelSeparator = " / "

  /**
    * Whether the text contains the pattern, where `*` stands for any text
    */
  def contains(pattern: String, text: String): Boolean =
    var pos = 0
    pattern
      .split('*')
      .forall { part =>
        val found = text.indexOf(part, pos)
        pos = found + part.length
        found >= 0
      }

  /**
    * Whether a test can be selected by the pattern. Levels missing from either side match, so that
    * the parents of a matching test run, and so do all tests inside it.
    */
  def matches(pattern: String, fullName: String): Boolean =
    // The whole name is also compared, since a test name can contain ` / ` itself
    contains(pattern, fullName) ||
      levels(pattern).zip(levels(fullName)).forall((p, name) => contains(p, name))

  private def levels(name: String): Array[String] = name.split(levelSeparator)

end TestNamePattern
