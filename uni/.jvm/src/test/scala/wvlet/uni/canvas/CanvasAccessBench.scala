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
package wvlet.uni.canvas

/**
  * Measures the per-value read and write paths that a query engine runs in its inner loops:
  *
  * {{{
  * ./sbt "uniJVM/Test/runMain wvlet.uni.canvas.CanvasAccessBench"
  * }}}
  *
  * Each round runs every variant once, in turn, and the table shows the minimum ns per value.
  * `segment` is plain MemorySegment code in Java with static final layouts, the upper bound for an
  * off-heap canvas.
  */
object CanvasAccessBench:
  private val size   = 1024 * 1024
  private val rounds = 80
  private var sink   = 0L

  private def sumInts(c: Canvas, n: Int): Long =
    var s = 0L
    var i = 0
    while i < n do
      s += c.readInt(i * 4L)
      i += 1
    s

  private def sumLongs(c: Canvas, n: Int): Long =
    var s = 0L
    var i = 0
    while i < n do
      s += c.readLong(i * 8L)
      i += 1
    s

  private def writeLongs(c: Canvas, n: Int): Unit =
    var i = 0
    while i < n do
      c.writeLong(i * 8L, i)
      i += 1

  // Copy the canvas in batches of 1024 values, as an engine does per vector
  private def readLongBatches(c: Canvas, dest: Array[Long], n: Int): Unit =
    var i = 0
    while i < n do
      c.readLongs(i * 8L, dest, i, 1024)
      i += 1024

  private def sumArray(a: Array[Long]): Long =
    var s = 0L
    var i = 0
    while i < a.length do
      s += a(i)
      i += 1
    s

  def main(args: Array[String]): Unit =
    val allocator = OffHeapMemoryAllocator()
    val heap      = Canvas.newCanvas(size)
    val ffm = FfmCanvas.allocate(allocator, size, FfmCanvas.usesMalloc).asInstanceOf[FfmCanvas]
    ffm.fill(0)
    val arr  = Array.ofDim[Long](size / 8)
    val ints = Array.ofDim[Int](size / 4)
    val n4   = size / 4
    val n8   = size / 8

    case class Case(name: String, values: Int, body: () => Unit)
    val cases = Seq(
      Case("sumLongs/array", n8, () => sink += sumArray(arr)),
      Case("sumInts/heap", n4, () => sink += sumInts(heap, n4)),
      Case("sumInts/ffm", n4, () => sink += sumInts(ffm, n4)),
      Case("sumInts/segment", n4, () => sink += SegmentBaseline.sumInts(ffm.segment, n4)),
      Case("sumLongs/heap", n8, () => sink += sumLongs(heap, n8)),
      Case("sumLongs/ffm", n8, () => sink += sumLongs(ffm, n8)),
      Case("sumLongs/segment", n8, () => sink += SegmentBaseline.sumLongs(ffm.segment, n8)),
      Case("writeLongs/heap", n8, () => writeLongs(heap, n8)),
      Case("writeLongs/ffm", n8, () => writeLongs(ffm, n8)),
      Case("writeLongs/segment", n8, () => SegmentBaseline.writeLongs(ffm.segment, n8)),
      Case("bulk readInts/heap", n4, () => heap.readInts(0, ints, 0, n4)),
      Case("bulk readInts/ffm", n4, () => ffm.readInts(0, ints, 0, n4)),
      Case("bulk readLongs/heap", n8, () => heap.readLongs(0, arr, 0, n8)),
      Case("bulk readLongs/ffm", n8, () => ffm.readLongs(0, arr, 0, n8)),
      Case("1K batches readLongs/heap", n8, () => readLongBatches(heap, arr, n8)),
      Case("1K batches readLongs/ffm", n8, () => readLongBatches(ffm, arr, n8)),
      Case(
        "1K batches readLongs/segment",
        n8,
        () => SegmentBaseline.copyLongBatches(ffm.segment, arr, n8)
      ),
      Case(
        "1K batches VarHandle loop/heap array",
        n8,
        () => SegmentBaseline.loopLongBatches(heap.asInstanceOf[HeapCanvas].array, arr, n8)
      ),
      Case("bulk writeLongs/heap", n8, () => heap.writeLongs(0, arr, 0, n8)),
      Case("bulk writeLongs/ffm", n8, () => ffm.writeLongs(0, arr, 0, n8))
    )
    val best = Array.fill(cases.size)(Double.MaxValue)
    for _ <- 0 until rounds do
      cases
        .zipWithIndex
        .foreach { (c, i) =>
          val start = System.nanoTime()
          var k     = 0
          while k < 10 do
            c.body()
            k += 1
          val ns = (System.nanoTime() - start).toDouble / 10 / c.values
          best(i) = math.min(best(i), ns)
        }
    println(s"Java ${Runtime.version()}, malloc: ${FfmCanvas.usesMalloc}, ${size / 1024} KB")
    println("| Case | ns/value |")
    println("|------|---------:|")
    cases
      .zipWithIndex
      .foreach { (c, i) =>
        println(f"| ${c.name} | ${best(i)}%.3f |")
      }
    // Bytes allocated per 1K-value bulk call, after warm-up; escape analysis should remove the
    // ByteBuffer views of heap canvases
    val mx = java
      .lang
      .management
      .ManagementFactory
      .getThreadMXBean
      .asInstanceOf[com.sun.management.ThreadMXBean]
    for (name, c) <- Seq("heap" -> heap, "ffm" -> ffm) do
      val before = mx.getCurrentThreadAllocatedBytes
      readLongBatches(c, arr, n8)
      val calls = n8 / 1024
      println(
        f"Allocated bytes per readLongs call (${name}): ${(
            mx.getCurrentThreadAllocatedBytes - before
          ).toDouble / calls}%.1f"
      )
    ffm.close()
    if sink == 42 then
      println(sink)

  end main

end CanvasAccessBench
