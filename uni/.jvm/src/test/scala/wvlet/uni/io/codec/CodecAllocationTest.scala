package wvlet.uni.io.codec

import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.Gzip
import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen
import wvlet.uni.test.check.PropertyConfig

import java.lang.management.ManagementFactory

/**
  * Property: whatever size a header declares, and however its bytes are corrupted, a decoder
  * allocates at most what its input can expand to, plus a constant. Measured with the JVM's
  * per-thread allocation counter, which counts every array a decoder asks for, even one it fails
  * right after.
  */
class CodecAllocationTest extends UniTest:
  FileSystemInit.init()
  import CodecTestData.*

  override protected def propertyConfig: PropertyConfig = PropertyConfig
    .default
    .withMinSuccessful(300)

  private val threads = ManagementFactory
    .getThreadMXBean
    .asInstanceOf[com.sun.management.ThreadMXBean]

  private def allocatedBy(f: => Any): Long =
    val id     = Thread.currentThread().threadId()
    val before = threads.getThreadAllocatedBytes(id)
    try
      f
    catch
      case _: CodecException | _: java.io.IOException =>
        ()
    threads.getThreadAllocatedBytes(id) - before

  // Room for tables, literal buffers, the first output buffer, and the counter's own noise
  private val Slack = 32L << 20

  /** A decoder under test: its largest legal expansion, seeds, and how to call it */
  private case class Target(
      name: String,
      ratio: Long,
      seeds: Seq[Array[Byte]],
      decode: (Array[Byte], Int) => Any
  )

  private lazy val targets = Seq(
    Target(
      "snappy",
      32,
      Seq(SnappyCompressor.compress(text(5000, 1), 5000)),
      (b, n) => Snappy.decompress(b, 0, b.length, n)
    ),
    Target(
      "lz4",
      256,
      Seq(Lz4Compressor.compress(text(5000, 1), 5000)),
      (b, n) => Lz4.decompress(b, 0, b.length, n)
    ),
    Target(
      "lz4-frame",
      256,
      Seq(Lz4Frame.compress(text(5000, 1), 0, 5000)),
      (b, n) => Lz4Frame.decompress(b, 0, b.length, n)
    ),
    Target(
      "zstd",
      32768,
      Seq(file("small.3.zst"), file("repeat.19.zst"), file("text.frames.zst")),
      (b, n) => Zstd.decompress(b, 0, b.length, n)
    ),
    Target(
      "brotli",
      32768,
      Seq(file("small.q5.br"), file("repeat.q11.br"), file("x3m.q11.br")),
      (b, n) => Brotli.decompress(b, 0, b.length, n)
    ),
    Target(
      "gzip",
      1032,
      Seq(file("small.gz"), file("repeat.gz")),
      (b, n) => Inflate.gunzip(b, n, math.max(0, n))
    ),
    Target(
      "gzip-zlib",
      1032,
      Seq(file("small.gz"), file("repeat.gz")),
      (b, n) => Gzip.decompress(b, math.max(0, n))
    )
  )

  /** A seed with a few bytes overwritten, and a declared size from small to 2 GiB */
  private def inputs(t: Target): Gen[(Array[Byte], Int)] =
    for
      seed  <- Gen.oneOf(t.seeds)
      edits <- Gen.listOf(Gen.chooseNum(0, Int.MaxValue).zip(Gen.chooseNum(0, 255)))
      size  <- Gen.frequency(
        2 -> Gen.const(Int.MaxValue - 8),
        2 -> Gen.chooseNum(0, Int.MaxValue - 8),
        1 -> Gen.chooseNum(0, 1 << 20),
        1 -> Gen.const(-1)
      )
    yield
      val b = seed.clone()
      if b.nonEmpty then
        edits
          .take(8)
          .foreach { (at, v) =>
            b(at % b.length) = v.toByte
          }
      (b, size)

  for t <- targets do
    test(s"${t.name} allocates at most what its input can expand to") {
      // Load lazy tables first, so they don't count against the first sample
      t.seeds.foreach(s => allocatedBy(t.decode(s, 1 << 20)))
      forAll(inputs(t)) { (bytes, size) =>
        val used  = allocatedBy(t.decode(bytes, size))
        val bound = Slack + 2 * t.ratio * bytes.length
        if used > bound then
          fail(s"${t.name}: ${bytes.length} bytes declaring ${size} allocated ${used} bytes")
      }
    }

  test("gzip with many empty members allocates no buffer per member") {
    val member = Array[Int](0x1f, 0x8b, 8, 0, 0, 0, 0, 0, 0, 0xff, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0)
      .map(_.toByte)
    val src  = Array.concat(Seq.fill(50000)(member)*)
    val used = allocatedBy(Inflate.gunzip(src, src.length * 8))
    (used < Slack + 2L * src.length) shouldBe true
  }

end CodecAllocationTest
