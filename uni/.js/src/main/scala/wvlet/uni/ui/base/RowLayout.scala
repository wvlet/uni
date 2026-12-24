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

  /** Rows of different heights, found by offset. */
  trait Searched extends RowLayout:
    protected def count: Int

    /** The last row that starts at or above `y`. */
    def rowAt(y: Double): Int

    override def inView(scrollTop: Double, viewportHeight: Double): (Int, Int) =
      val first = rowAt(scrollTop)
      (first, rowAt(scrollTop + viewportHeight) - first + 1)

  /** Heights known up front: running totals. */
  class Variable(heights: Iterable[Int]) extends Searched:
    private val tops: Array[Double] =
      heights.iterator.map(h => math.max(0, h).toDouble).scanLeft(0.0)(_ + _).toArray

    override protected def count: Int = tops.length - 1

    override def top(i: Int): Double = tops(i)

    override def rowAt(y: Double): Int =
      var lo = 0
      var hi = math.max(0, count - 1)
      while lo < hi do
        val mid = (lo + hi + 1) >>> 1
        if tops(mid) <= y then
          lo = mid
        else
          hi = mid - 1
      lo

  end Variable

  /**
    * Rows whose heights are corrected one at a time, as they are measured. A Fenwick tree makes a
    * correction, an offset, and a search O(log n) each.
    */
  class Measured(estimates: Iterable[Double]) extends Searched:
    private val heights: Array[Double] = estimates.iterator.map(math.max(0.0, _)).toArray
    // sums(i) is the total of the `i & -i` rows that end at row i - 1
    private val sums: Array[Double] =
      val t = Array.ofDim[Double](heights.length + 1)
      for i <- 1 to heights.length do
        t(i) += heights(i - 1)
        val parent = i + (i & -i)
        if parent < t.length then
          t(parent) += t(i)
      t

    override protected def count: Int = heights.length

    def height(i: Int): Double = heights(i)

    def setHeight(i: Int, h: Double): Unit =
      val change = h - heights(i)
      heights(i) = h
      var n = i + 1
      while n < sums.length do
        sums(n) += change
        n += n & -n

    override def top(i: Int): Double =
      var n     = i
      var total = 0.0
      while n > 0 do
        total += sums(n)
        n -= n & -n
      total

    override def rowAt(y: Double): Int =
      var row  = 0
      var rest = y
      var step = Integer.highestOneBit(count)
      while step > 0 do
        val next = row + step
        if next <= count && sums(next) <= rest then
          row = next
          rest -= sums(next)
        step >>= 1
      math.max(0, math.min(row, count - 1))

  end Measured

end RowLayout
