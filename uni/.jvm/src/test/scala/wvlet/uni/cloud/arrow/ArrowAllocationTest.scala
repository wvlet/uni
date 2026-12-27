package wvlet.uni.cloud.arrow

import wvlet.uni.test.UniTest

import java.io.ByteArrayInputStream
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The memory that a stream makes its reader allocate, by the per-thread allocation counter */
class ArrowAllocationTest extends UniTest:
  import ArrowSchemaSamples.*

  private val threads = ManagementFactory
    .getThreadMXBean
    .asInstanceOf[com.sun.management.ThreadMXBean]

  private def allocatedBy(f: => Any): Long =
    val id     = Thread.currentThread().threadId()
    val before = threads.getThreadAllocatedBytes(id)
    f
    threads.getThreadAllocatedBytes(id) - before

  private def int32(n: Int): Array[Byte] = ByteBuffer
    .allocate(4)
    .order(ByteOrder.LITTLE_ENDIAN)
    .putInt(n)
    .array()

  private def rejects(bytes: Array[Byte]): Unit =
    intercept[ArrowException] {
      Arrow.openStream(ByteArrayInputStream(bytes)).readBatches().foreach(_ => ())
    }.getMessage shouldContain "truncated"

  test("not allocate the metadata length that a short stream declares") {
    val header = int32(-1) ++ int32(ArrowReading.MaxMetadataLength)
    val stream = Arrow.toStreamBytes(schema, Seq(batch()))
    // As the first message, and after the messages of a whole stream without its end marker
    Seq(header ++ new Array[Byte](16), stream.dropRight(8) ++ header).foreach { bytes =>
      rejects(bytes)
      (allocatedBy(rejects(bytes)) < (4L << 20)) shouldBe true
    }
  }

  test("read metadata longer than its first buffer") {
    // Field names of 200 KiB in all
    val wide = ArrowSchema(
      (0 until 200).map(i => schema.fields.head.copy(name = s"${"x" * 1024}${i}"))
    )
    val bytes = Arrow.toStreamBytes(wide, Seq.empty)
    (bytes.length > 2 * ArrowReading.InitialMetadataBuffer) shouldBe true
    Arrow.openStream(ByteArrayInputStream(bytes)).schema shouldBe wide
  }

end ArrowAllocationTest
