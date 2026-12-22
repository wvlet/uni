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

import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given

import scala.language.implicitConversions

/** A label with the letters a search matched in `mark` elements. */
private[ui] object MatchedText:
  def apply(text: String, positions: Seq[Int], markClass: String): DomNode =
    if positions.isEmpty then
      span(text)
    else
      val marked = positions.toSet
      // Runs of matched and unmatched letters
      val runs =
        text
          .indices
          .foldLeft(List.empty[(Boolean, StringBuilder)]) { (acc, i) =>
            val m = marked.contains(i)
            acc match
              case (`m`, sb) :: _ =>
                sb += text.charAt(i)
                acc
              case _ =>
                (m, StringBuilder().append(text.charAt(i))) :: acc
          }
          .reverse
      span(
        runs.map { (m, sb) =>
          if m then
            mark(cls -> markClass, sb.toString)
          else
            span(sb.toString)
        }
      )

end MatchedText
