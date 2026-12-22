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

import scala.scalajs.js
import scala.scalajs.js.JSNumberOps.*

/**
  * Reads and writes numbers the way people of one language type them: "1,5" is one and a half in
  * German, and "1,500" is fifteen hundred in English.
  *
  * @param decimal
  *   the decimal separator
  * @param group
  *   the thousands separator, which [[parse]] accepts and [[format]] leaves out
  */
private[ui] class NumberText(val decimal: Char, val group: Char):

  /**
    * The number in `text`, or None when it isn't one. Digits of any script and full-width text
    * count. A thousands separator must split the digits as that language does; elsewhere, a single
    * `,` or `.` is read as the decimal separator, so "1.5" is one and a half in German too.
    */
  def parse(text: String): Option[Double] =
    val s = text
      .asInstanceOf[js.Dynamic]
      .normalize("NFKC")
      .asInstanceOf[String]
      .filterNot(c => c.isWhitespace || c == '\u00a0' || c == '\u202f')
      .map {
        case '\u2212' =>
          '-'
        case '\u2019' =>
          '\''
        case c if c.isDigit =>
          ('0' + c.asDigit).toChar
        case c =>
          c
      }
    val unsigned          = s.stripPrefix("-").stripPrefix("+")
    val (whole, fraction) =
      unsigned.lastIndexOf(decimal.toInt) match
        case -1 =>
          (unsigned, None)
        case i =>
          (unsigned.take(i), Some(unsigned.drop(i + 1)))
    val digits =
      if whole.contains(group) && NumberText.isGrouped(whole, group) then
        Some(whole.filterNot(_ == group) + fraction.fold("")("." + _))
      else if fraction.isEmpty then
        // Not grouped, so a lone separator of another language is a decimal one
        Some(whole.replace(',', '.'))
      else
        Some(s"${whole}.${fraction.getOrElse("")}")
    digits
      .filter(d => NumberText.plain.matches(d) && s.length - unsigned.length <= 1)
      .flatMap(_.toDoubleOption)
      .map(v =>
        if s.startsWith("-") && v != 0 then
          -v
        else
          v
      )

  end parse

  /** The number without thousands separators, with exactly `decimals` decimals when given. */
  def format(v: Double, decimals: Option[Int]): String =
    if v.isNaN || v.isInfinity || v.abs >= 1e21 then
      v.toString
    else
      val s = decimals
        .fold(v)(NumberText.round(v, _))
        .toFixed(decimals.getOrElse(NumberText.decimalsOf(v)))
      // A small negative number rounds to "-0.00"
      val t =
        if s.startsWith("-") && s.forall(c => !c.isDigit || c == '0') then
          s.drop(1)
        else
          s
      t.replace('.', decimal)

end NumberText

private[ui] object NumberText:
  private val plain = "[0-9]+\\.?[0-9]*|\\.[0-9]+".r

  // 1,234,567 or, as in India, 12,34,567
  private def isGrouped(whole: String, group: Char): Boolean =
    val parts = whole.split(group.toString.replace(".", "\\."), -1).toSeq
    parts.size > 1 && parts.forall(p => p.nonEmpty && p.forall(_.isDigit)) &&
    parts.head.length <= 3 && !parts.head.startsWith("0") && parts.last.length == 3 &&
    parts.drop(1).dropRight(1).forall(p => p.length == 2 || p.length == 3)

  /** For a language tag such as `de`; the browser's language by default. */
  def of(language: js.UndefOr[String] = js.undefined): NumberText =
    val parts = js
      .Dynamic
      .newInstance(js.Dynamic.global.Intl.NumberFormat)(language)
      .formatToParts(-1234567.5)
      .asInstanceOf[js.Array[js.Dynamic]]
    def find(kind: String, default: Char): Char = parts
      .find(_.`type`.asInstanceOf[String] == kind)
      .map(_.value.asInstanceOf[String])
      .flatMap(_.headOption)
      .getOrElse(default)
    val decimal = find("decimal", '.')
    val group   = find("group", ',')
    NumberText(
      decimal,
      if group == '\u2019' then
        '\''
      else
        group
    )

  lazy val browser: NumberText = of()

  /** How many decimals the shortest text of `v` has. */
  def decimalsOf(v: Double): Int =
    val s        = v.toString.toLowerCase
    val (m, exp) =
      s.indexOf('e') match
        case -1 =>
          (s, 0)
        case i =>
          (s.take(i), s.drop(i + 1).toInt)
    val written =
      m.indexOf('.') match
        case -1 =>
          0
        case i =>
          m.drop(i + 1).reverse.dropWhile(_ == '0').length
    math.max(0, math.min(100, written - exp))

  /** `a + b` without floating-point noise: 0.1 + 0.2 is 0.3. */
  def add(a: Double, b: Double): Double =
    val sum = a + b
    if sum.isInfinity || sum.isNaN || sum.abs >= 1e21 then
      sum
    else
      sum.toFixed(math.max(decimalsOf(a), decimalsOf(b))).toDouble

  /** `step` taken `n` times, without floating-point noise. */
  def times(step: Double, n: Int): Double = (step * n).toFixed(decimalsOf(step)).toDouble

  /** `v` rounded to `decimals` decimals as it is written: 1.005 to 1.01, not to 1.00. */
  def round(v: Double, decimals: Int): Double =
    if v.isNaN || v.isInfinity || v.abs >= 1e21 then
      v
    else
      BigDecimal(v.toString).setScale(decimals, BigDecimal.RoundingMode.HALF_UP).toDouble

end NumberText
