package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.io.CRC32
import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

import java.io.ByteArrayOutputStream

/**
  * Deletion vectors from an untrusted table: a small blob can't expand to billions of positions,
  * and positions must arrive in order
  */
class IcebergDeletesHostileTest extends UniTest:

  private class Out:
    val b                  = ByteArrayOutputStream()
    def u16(v: Int): Unit  = (0 until 2).foreach(i => b.write(v >>> (8 * i)))
    def i32(v: Int): Unit  = (0 until 4).foreach(i => b.write(v >>> (8 * i)))
    def i64(v: Long): Unit = (0 until 8).foreach(i => b.write((v >>> (8 * i)).toInt))
    def bytes: Array[Byte] = b.toByteArray

  /** A bitmap of one 64-bit bucket whose containers are all runs: key -> (start, length - 1) */
  private def runBitmap(containers: Seq[(Int, Seq[(Int, Int)])]): Array[Byte] =
    val out = Out()
    out.i64(1)
    out.i32(0)
    val n = containers.size
    out.i32(12347 | ((n - 1) << 16))
    (0 until (n + 7) / 8).foreach(_ => out.b.write(0xff))
    containers.foreach { (key, runs) =>
      out.u16(key)
      out.u16(runs.map(_._2 + 1).sum.min(65536) - 1)
    }
    if n >= 4 then
      (0 until n).foreach(_ => out.i32(0))
    containers.foreach { (_, runs) =>
      out.u16(runs.size)
      runs.foreach { (s, len) =>
        out.u16(s)
        out.u16(len)
      }
    }
    out.bytes

  private def be(v: Int): Array[Byte] = Array(v >>> 24, v >>> 16, v >>> 8, v).map(_.toByte)

  private def file(bitmap: Array[Byte]): (Array[Byte], Int) =
    val body = Array(0xd1, 0xd3, 0x39, 0x64).map(_.toByte) ++ bitmap
    val blob = be(body.length) ++ body ++ be(CRC32.compute(body))
    ("PFA1".getBytes ++ blob, blob.length)

  private def read(bitmap: Array[Byte], cardinality: Long): Array[Long] =
    val (f, size) = file(bitmap)
    IcebergDeletes.deletionVector(f, 4, size, "t.puffin", cardinality)

  private def rejects(bitmap: Array[Byte], cardinality: Long, message: String): Unit =
    intercept[ParquetException](read(bitmap, cardinality)).getMessage shouldContain message

  test("runs that expand past record_count fail before expanding") {
    // 1000 containers, each one run of 65536 positions: 65 million positions from 10 KB
    val full = runBitmap((0 until 1000).map(k => k -> Seq(0 -> 65535)))
    rejects(full, 100, "more than 100 positions")
    read(runBitmap(Seq(0 -> Seq(0 -> 9))), 10).toSeq shouldBe (0L until 10L)
    rejects(runBitmap(Seq(0 -> Seq(0 -> 9))), 9, "more than 9 positions")
  }

  test("repeated or decreasing keys and overlapping runs are rejected") {
    rejects(runBitmap(Seq(1 -> Seq(0 -> 0), 1 -> Seq(0 -> 0))), 10, "doesn't follow")
    rejects(runBitmap(Seq(2 -> Seq(0 -> 0), 1 -> Seq(0 -> 0))), 10, "doesn't follow")
    rejects(runBitmap(Seq(0 -> Seq(10 -> 5, 12 -> 5))), 100, "doesn't follow")
    rejects(runBitmap(Seq(0 -> Seq(65000 -> 1000))), 10_000, "leaves its container")
  }

  test("a blob offset near Long.MaxValue is outside the file") {
    val (f, size) = file(runBitmap(Seq(0 -> Seq(0 -> 0))))
    intercept[ParquetException] {
      IcebergDeletes.deletionVector(f, Long.MaxValue - 4, size, "t.puffin", 1)
    }.getMessage shouldContain "outside the file"
  }

  test("written deletion vectors read back") {
    val positions = Gen
      .listOf(Gen.oneOfGen(Gen.chooseNum(0L, 70_000L), Gen.chooseNum(0L, Long.MaxValue / 2)))
      .map(_.distinct.sorted.toArray)
    forAll(positions) { (ps: Array[Long]) =>
      val blob = IcebergDeletes.deletionVectorBlob(ps)
      IcebergDeletes.deletionVector(blob, 0, blob.length, "t.puffin", ps.length).toSeq shouldBe
        ps.toSeq
    }
  }

end IcebergDeletesHostileTest
