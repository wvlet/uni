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
package wvlet.uni.cli.launcher

/**
  * Finds the command or option that a mistyped name most likely means
  */
private[launcher] object NameSuggestion:

  /**
    * The name with the fewest edits from the typed one, unless too much of it differs
    */
  def closest(typed: String, names: Seq[String]): Option[String] = names
    .map(n => n -> distance(typed.toLowerCase, n.toLowerCase))
    .filter(_._2 <= math.min(2, (typed.length + 1) / 3))
    .minByOption(_._2)
    .map(_._1)

  /**
    * The closest long option, or one that only adds words in front, as `--aws-profile` does for
    * `--profile`
    */
  def closestOption(typed: String, prefixes: Seq[String]): Option[String] =
    val longNames = prefixes.filter(_.startsWith("--"))
    closest(typed, longNames).orElse(
      longNames.find(n => typed.startsWith("--") && typed.length > 3 && n.endsWith(typed.drop(1)))
    )

  /**
    * The number of insertions, deletions, replacements, and swaps of neighbors between two names
    */
  private def distance(a: String, b: String): Int =
    val d = Array.tabulate(a.length + 1, b.length + 1)((i, j) => i.max(j))
    for
      i <- 1 to a.length
      j <- 1 to b.length
    do
      val cost =
        if a(i - 1) == b(j - 1) then
          0
        else
          1
      d(i)(j) = (d(i - 1)(j) + 1).min(d(i)(j - 1) + 1).min(d(i - 1)(j - 1) + cost)
      if i > 1 && j > 1 && a(i - 1) == b(j - 2) && a(i - 2) == b(j - 1) then
        d(i)(j) = d(i)(j).min(d(i - 2)(j - 2) + 1)
    d(a.length)(b.length)

end NameSuggestion
