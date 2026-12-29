package wvlet.uni.io.codec

import wvlet.uni.test.UniTest

/**
  * The ZSTD decoder's loops: inputs of every size near the ends of the fast loops, sequences too
  * long for one 8-byte load, and corrupt inputs. All decode into a longer buffer that holds other
  * bytes, which must stay as they were past the output.
  */
class ZstdDecodeTest extends UniTest:
  private val Slack = 40
  private val Dirty = 0x5a.toByte

  /** Decodes into a dirty buffer. Returns whether it succeeded, and fails on any other exception */
  private def decode(z: Array[Byte], out: Array[Byte], size: Int): Boolean =
    java.util.Arrays.fill(out, Dirty)
    val ok =
      try
        Zstd.decompressInto(z, 0, z.length, out, size)
        true
      catch
        case e: CodecException =>
          false
    var i = size
    while i < out.length do
      if out(i) != Dirty then
        fail(s"wrote at ${i}, past the output of ${size} bytes")
      i += 1
    ok

  private def roundTrip(src: Array[Byte], level: Int = 3): Unit =
    val z   = ZstdCompressor.compress(src, src.length, level)
    val out = new Array[Byte](src.length + Slack)
    if !decode(z, out, src.length) || !java.util.Arrays.equals(out.take(src.length), src) then
      fail(s"${src.length} bytes at level ${level} differ")

  // Skewed bytes, which get Huffman codes of many lengths and few matches
  private def skewed(rnd: scala.util.Random, n: Int): Array[Byte] =
    Array.fill[Byte](n)(math.min(80, math.abs(rnd.nextGaussian() * 16)).toByte)

  // Columnar data: short literals between short matches at mixed offsets
  private def columnar(rnd: scala.util.Random, n: Int): Array[Byte] =
    val out = new Array[Byte](n)
    var i   = 0
    while i < n do
      val offset =
        1 +
          rnd.nextInt(
            if rnd.nextBoolean() then
              12
            else
              2000
          )
      val len = 4 + rnd.nextInt(16)
      var k   = 0
      while k < len && i < n do
        out(i) =
          if i >= offset then
            out(i - offset)
          else
            rnd.nextInt(8).toByte
        i += 1
        k += 1
      if i < n then
        out(i) = rnd.nextInt(256).toByte
        i += 1
    out

  test("decode every small size, through one and four Huffman streams") {
    val rnd = scala.util.Random(1)
    (0 to 300).foreach(n => roundTrip(skewed(rnd, n)))
    (1010 to 1100).foreach(n => roundTrip(skewed(rnd, n)))
  }

  test("decode columnar data of several sizes and levels") {
    val rnd = scala.util.Random(2)
    Seq(200, 5000, 131072, 131073, 200000).foreach { n =>
      val src = columnar(rnd, n)
      Seq(1, 3, 6).foreach(level => roundTrip(src, level))
    }
  }

  test("decode sequences of more than 56 bits") {
    // Long literals and long, far matches: the lengths and offsets alone take over 40 bits
    val rnd   = scala.util.Random(3)
    val far   = Array.fill[Byte](40000)(rnd.nextInt(256).toByte)
    val parts = (0 until 6).flatMap { i =>
      Seq(Array.fill[Byte](20000 + i)(rnd.nextInt(256).toByte), far.drop(i))
    }
    roundTrip(far ++ parts.flatten)
  }

  test("stop wide copies at the output's end") {
    // A frame built by hand: a raw block, then 3-byte matches at far offsets with RLE tables. The
    // 16 offset bits of each keep the fast loop going until 12 bytes before the output's end
    val prefix  = Array.tabulate[Byte](70000)(i => (i * 31 + (i >>> 8)).toByte)
    val offsets = Seq(65540, 69000, 65600, 70000, 66000)
    val size    = prefix.length + offsets.size * 3
    def header(last: Int, blockType: Int, n: Int): Array[Byte] =
      val h = (n << 3) | (blockType << 1) | last
      Array[Byte](h.toByte, (h >>> 8).toByte, (h >>> 16).toByte)
    // Read backward, so the first sequence's offset is written last, above it only the end marker
    val stream =
      offsets
        .reverse
        .flatMap { o =>
          val v = o + 3 - 65536
          Seq(v.toByte, (v >>> 8).toByte)
        }
        .toArray :+ 1.toByte
    // No literals, 5 sequences, RLE codes: literal length 0, offset 16, match length 3
    val body = Array[Byte](0, offsets.size.toByte, 0x54, 0, 16, 0) ++ stream
    val z    =
      Array[Byte](0x28, 0xb5.toByte, 0x2f, 0xfd.toByte, 0xa0.toByte) ++
        (0 until 4).map(i => (size >>> (8 * i)).toByte) ++ header(0, 0, prefix.length) ++ prefix ++
        header(1, 2, body.length) ++ body
    val expected = scala.collection.mutable.ArrayBuffer.from(prefix)
    offsets.foreach { o =>
      (0 until 3).foreach(_ => expected += expected(expected.length - o))
    }
    val out = new Array[Byte](size + Slack)
    decode(z, out, size) shouldBe true
    java.util.Arrays.equals(out.take(size), expected.toArray) shouldBe true
  }

  test("read bits across the start of a stream") {
    val bytes = Array[Byte](0x35, 0x7f, 0xa1.toByte, 0x9c.toByte)
    val value = 0x9ca17f35L
    for
      pos <- -40 to 31
      n   <- 0 to math.min(31, 32 - pos)
    do
      val bits = (0 until n)
        .map { i =>
          val p = pos + i
          if p >= 0 && ((value >>> p) & 1) == 1 then
            1 << i
          else
            0
        }
        .sum
      if BackwardBitReader.bitsAt(bytes, 0, pos, n) != bits then
        fail(s"${n} bits at ${pos} differ")
  }

  test("read the bits of a table description up to and past its end") {
    val bytes = Array[Byte](0x35, 0x7f, 0xa1.toByte, 0x9c.toByte, 0x5b, 0x11, 0x22)
    val end   = 5
    val value = 0x5b9ca17f35L
    for
      pos <- 0 to 48
      n   <- 0 to 16
    do
      val r = ForwardBitReader(bytes, 0, end)
      r.skip(pos)
      // The bytes at and after the end must read as zeros
      if r.read(n) != ((value >>> pos) & ((1L << n) - 1)).toInt then
        fail(s"${n} bits at ${pos} differ")
      r.bytesUsed shouldBe (pos + n + 7) / 8
  }

  test("decode frames in a row whose literals and sizes grow and shrink") {
    val rnd    = scala.util.Random(5)
    val sizes  = Seq(0, 1, 40, 3000, 200, 17, 60000, 900, 150000, 5)
    val inputs = sizes.map(n => skewed(rnd, n)) ++ sizes.map(n => columnar(rnd, n))
    val z      = inputs.flatMap(src => ZstdCompressor.compress(src, src.length)).toArray
    val all    = inputs.flatten.toArray
    val out    = new Array[Byte](all.length + Slack)
    decode(z, out, all.length) shouldBe true
    java.util.Arrays.equals(out.take(all.length), all) shouldBe true
    val grown = Zstd.decompressUnknownSize(z, 0, z.length, all.length, verifyChecksum = false)
    java.util.Arrays.equals(grown, all) shouldBe true
    intercept[CodecSizeLimitException] {
      Zstd.decompressUnknownSize(z, 0, z.length, all.length - 1, verifyChecksum = false)
    }
  }

  test("reject frames that decode to more than expected, without writing them") {
    val rnd    = scala.util.Random(4)
    val inputs = Seq(
      skewed(rnd, 3000),
      columnar(rnd, 3000),
      Array.fill[Byte](3000)(7),                      // RLE block
      Array.fill[Byte](3000)(rnd.nextInt(256).toByte) // raw block
    )
    inputs.foreach { src =>
      val z = ZstdCompressor.compress(src, src.length)
      // The room past the stated size would hold the whole output
      val out = new Array[Byte](src.length * 2)
      Seq(0, 1, 100, src.length - 1).foreach(size => decode(z, out, size) shouldBe false)
    }
  }

  test("fail with CodecException on corrupt input") {
    val rnd = scala.util.Random(5)
    Seq(skewed(rnd, 1500), columnar(rnd, 3000), skewed(rnd, 600)).foreach { src =>
      val z   = ZstdCompressor.compress(src, src.length)
      val out = new Array[Byte](src.length + Slack)
      for i <- z.indices do
        val bad = z.clone()
        bad(i) = (bad(i) ^ (1 << rnd.nextInt(8))).toByte
        // Some flips still give a valid frame; none may throw anything but CodecException
        decode(bad, out, src.length)
      for n <- z.indices by 7 do
        decode(z.take(n), out, src.length) shouldBe false
    }
  }

end ZstdDecodeTest
