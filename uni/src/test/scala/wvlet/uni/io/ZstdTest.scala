package wvlet.uni.io

import wvlet.uni.io.codec.CodecTestData
import wvlet.uni.test.UniTest

class ZstdTest extends UniTest:
  FileSystemInit.init()

  private def same(a: Array[Byte], b: Array[Byte]): Boolean = java.util.Arrays.equals(a, b)

  // A frame header without a content size (a 1 MiB window), followed by the given blocks
  private def frame(blocks: Array[Byte]*): Array[Byte] =
    Array(0x28, 0xb5, 0x2f, 0xfd, 0x00, 0x50).map(_.toByte) ++ blocks.flatten

  private def block(blockType: Int, size: Int, last: Boolean): Array[Byte] =
    val h =
      (size << 3) |
        (blockType << 1) | (
          if last then
            1
          else
            0
        )
    Array(h.toByte, (h >>> 8).toByte, (h >>> 16).toByte)

  private def rle(size: Int, last: Boolean): Array[Byte] = block(1, size, last) :+ 'x'.toByte

  for (name, gen) <- CodecTestData.inputs do
    test(s"round-trip ${name}") {
      val in = gen()
      for level <- Seq(1, 3, 9) do
        same(Zstd.decompress(Zstd.compress(in, level)), in) shouldBe true
    }

    // Files of the zstd command, with checksums except for nocheck, and several frames in frames
    test(s"read ${name} written by zstd") {
      val in = gen()
      for tag <- Seq("3", "long", "nocheck", "frames") do
        same(Zstd.decompress(CodecTestData.file(s"${name}.${tag}.zst")), in) shouldBe true
    }

  test("read highly compressible frames without a content size") {
    val blocks = (1 to 64).map(i => rle(128 * 1024, last = i == 64))
    val out    = Zstd.decompress(frame(blocks*))
    out.length shouldBe 8 * 1024 * 1024
    out.forall(_ == 'x') shouldBe true
  }

  test("accept exactly maxSize bytes and reject one more") {
    val withSize    = Zstd.compress(CodecTestData.text(300000, 1))
    val withoutSize = frame(rle(100000, last = false), rle(100000, last = true))
    // Compressed blocks without a content size reach the limit inside a block
    val streamed = frame(withSize.drop(9))
    for (data, n) <- Seq((withSize, 300000), (withoutSize, 200000), (streamed, 300000)) do
      Zstd.decompress(data, maxSize = n).length shouldBe n
      val e = intercept[ZstdSizeLimitException](Zstd.decompress(data, maxSize = n - 1))
      e.maxSize shouldBe n - 1
    Zstd.decompress(Zstd.compress(Array.emptyByteArray), maxSize = 0).length shouldBe 0
  }

  test("apply maxSize to the sum of frames") {
    val one = Zstd.compress(Array.fill(1000)('a'.toByte))
    Zstd.decompress(one ++ one, maxSize = 2000).length shouldBe 2000
    intercept[ZstdSizeLimitException](Zstd.decompress(one ++ one, maxSize = 1999))
  }

  test("reject content sizes past the limit, including unsigned 64-bit ones") {
    val header = Array(0x28, 0xb5, 0x2f, 0xfd, 0xe0).map(_.toByte)
    intercept[ZstdSizeLimitException](Zstd.decompress(header ++ Array.fill(8)(0xff.toByte)))
    intercept[ZstdSizeLimitException](Zstd.decompress(header ++ Array.fill(8)(0x7f.toByte)))
  }

  test("reject blocks larger than the format allows") {
    val e = intercept[ZstdException](Zstd.decompress(frame(rle(128 * 1024 + 1, last = true))))
    e.getMessage shouldContain "block size"
  }

  test("reject blocks larger than the frame's window") {
    val header = Array(0x28, 0xb5, 0x2f, 0xfd, 0x00, 0x00).map(_.toByte) // a 1 KiB window
    Zstd.decompress(header ++ rle(1024, last = true)).length shouldBe 1024
    val e = intercept[ZstdException](Zstd.decompress(header ++ rle(1025, last = true)))
    e.getMessage shouldContain "block size"
  }

  test("copy the output few times when many small frames grow it") {
    // Growing by one frame at a time would copy all earlier output for each of these frames
    val one =
      Array(0x28, 0xb5, 0x2f, 0xfd, 0x60, 0x00, 0x03).map(_.toByte) ++ rle(1024, last = true)
    val n =
      if isScalaJVM then
        100000
      else
        2000
    val frames = new Array[Byte](one.length * n)
    for i <- 0 until n do
      System.arraycopy(one, 0, frames, i * one.length, one.length)
    val start = System.nanoTime()
    Zstd.decompress(frames).length shouldBe n * 1024
    val millis = (System.nanoTime() - start) / 1000000
    debug(s"decoded ${n} frames in ${millis} ms")
    if isScalaJVM then
      // Under 1 s with doubling, and minutes without
      (millis < 20000) shouldBe true
  }

  test("verify checksums") {
    for name <- Seq("empty", "small", "text", "mixed") do
      val data = CodecTestData.file(s"${name}.3.zst").clone()
      data(data.length - 1) = (data.last ^ 1).toByte
      val e = intercept[ZstdException](Zstd.decompress(data))
      e.getMessage shouldContain "checksum"
  }

  test("fail only with ZstdException on corrupt data") {
    val good = CodecTestData.file("text.3.zst")
    val rnd  = scala.util.Random(7)
    val n    =
      if isScalaJVM then
        500
      else
        30
    for _ <- 0 until n do
      val bad = good.clone()
      bad(rnd.nextInt(bad.length)) = rnd.nextInt().toByte
      val data = bad.take(rnd.nextInt(bad.length) + 1)
      try
        Zstd.decompress(data, maxSize = 1 << 20)
      catch
        case _: ZstdException =>
        // expected
  }

  test("report errors as IOException") {
    intercept[java.io.IOException](Zstd.decompress("not zstd".getBytes("UTF-8")))
    intercept[IllegalArgumentException](Zstd.compress(Array.emptyByteArray, 0))
    intercept[IllegalArgumentException](Zstd.compress(Array.emptyByteArray, 23))
    intercept[IllegalArgumentException](Zstd.decompress(Array.emptyByteArray, -1))
  }

  test("compressFile and decompressFile") {
    val dir     = FileSystem.createTempDirectory("zstd-test")
    val content = "File content for compression test.\n" * 100
    val src     = dir / "original.txt"
    val zst     = dir / "original.txt.zst"
    val out     = dir / "recovered.txt"
    FileSystem.writeString(src, content)

    Zstd.compressFile(src, zst, 9)
    intercept[ZstdSizeLimitException](Zstd.decompressFile(zst, out, 10))
    FileSystem.exists(out) shouldBe false
    Zstd.decompressFile(zst, out)
    FileSystem.readString(out) shouldBe content

    Zstd.compressFile(src.posixPath, zst.posixPath)
    Zstd.decompressFile(zst.posixPath, out.posixPath)
    FileSystem.readString(out) shouldBe content
  }

end ZstdTest
