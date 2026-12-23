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

/** Where each row of a windowed list starts, in pixels below the first one. */
private[ui] trait RowLayout:
  /** The offset of row `i`. For the number of rows, it is the height of the whole list. */
  def top(i: Int): Double

  /** The first row in view and how many fit, as [[Windowing.inView]]. */
  def inView(scrollTop: Double, viewportHeight: Double): (Int, Int)

private[ui] object RowLayout:
  /** Rows of one height, which need no work per row. */
  class Fixed(rowHeight: Int) extends RowLayout:
    override def top(i: Int): Double = i.toDouble * rowHeight

    override def inView(scrollTop: Double, viewportHeight: Double): (Int, Int) = Windowing.inView(
      scrollTop,
      viewportHeight,
      rowHeight
    )

  /** Rows of different heights: running totals, searched by offset. */
  class Variable(heights: Iterable[Int]) extends RowLayout:
    private val tops: Array[Double] =
      heights.iterator.map(h => math.max(0, h).toDouble).scanLeft(0.0)(_ + _).toArray

    private def count: Int = tops.length - 1

    override def top(i: Int): Double = tops(i)

    // The last row that starts at or above `y`
    private def rowAt(y: Double): Int =
      var lo = 0
      var hi = math.max(0, count - 1)
      while lo < hi do
        val mid = (lo + hi + 1) >>> 1
        if tops(mid) <= y then
          lo = mid
        else
          hi = mid - 1
      lo

    override def inView(scrollTop: Double, viewportHeight: Double): (Int, Int) =
      val first = rowAt(scrollTop)
      (first, rowAt(scrollTop + viewportHeight) - first + 1)

  end Variable

end RowLayout
