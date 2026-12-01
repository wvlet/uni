package wvlet.uni.io.codec

import scala.collection.mutable.ArrayBuffer
import wvlet.uni.test.UniTest

/**
  * LZ4 blocks built sequence by sequence, so every literal length, match length, and offset reaches
  * the JVM's fast loop, its slower in-loop path, and the checked decoder that finishes each block
  */
class Lz4DecodeTest extends UniTest:
  private val rnd = scala.util.Random(11)

  // Scala Native takes a while to throw, and runs none of the JVM's loop, so it checks fewer of
  // the positions where decoding must fail
  private val step =
    if isScalaNative then
      9
    else
      1

  /** An LZ4 block and the bytes it decodes to */
  private class Block:
    val in  = ArrayBuffer.empty[Byte]
    val out = ArrayBuffer.empty[Byte]

    private def extraLength(n: Int): Unit =
      if n >= 15 then
        var rest = n - 15
        while rest >= 255 do
          in += -1
          rest -= 255
        in += rest.toByte

    /** A sequence as it is, whether or not a decoder accepts its offset */
    def raw(litLen: Int, offset: Int, matchLen: Int): Block =
      val ml = matchLen - 4
      in += ((litLen.min(15) << 4) | ml.min(15)).toByte
      extraLength(litLen)
      val literal = Array.fill(litLen)(rnd.nextInt(256).toByte)
      in ++= literal
      out ++= literal
      in += offset.toByte
      in += (offset >>> 8).toByte
      extraLength(ml)
      this

    def seq(litLen: Int, offset: Int, matchLen: Int): Block =
      raw(litLen, offset, matchLen)
      val from = out.length - offset
      for i <- 0 until matchLen do
        out += out(from + i)
      this

    /** The last sequence, which has literals only */
    def end(litLen: Int): Block =
      in += (litLen.min(15) << 4).toByte
      extraLength(litLen)
      val literal = Array.fill(litLen)(rnd.nextInt(256).toByte)
      in ++= literal
      out ++= literal
      this

    /** A sequence of the shape the JVM's fast loop takes, or one it handles on the side */
    def randomSeq(): Block =
      val litLen =
        rnd.nextInt(12) match
          case 0 =>
            rnd.nextInt(40)
          case 1 =>
            rnd.nextInt(600)
          case _ =>
            rnd.nextInt(6)
      val matchLen =
        rnd.nextInt(12) match
          case 0 =>
            4 + rnd.nextInt(40)
          case 1 =>
            4 + rnd.nextInt(600)
          case _ =>
            4 + rnd.nextInt(15)
      val have      = out.length + litLen
      val maxOffset =
        if rnd.nextInt(4) == 0 then
          have.min(16)
        else
          have.min(65535)
      if maxOffset == 0 then
        seq(1, 1, matchLen)
      else
        seq(litLen, 1 + rnd.nextInt(maxOffset), matchLen)

  end Block

  private def sameBytes(a: Array[Byte], aFrom: Int, b: Array[Byte]): Boolean =
    var i = 0
    while i < b.length && a(aFrom + i) == b(i) do
      i += 1
    i == b.length

  /**
    * Decodes the block from the middle of a longer array into the middle of a dirty buffer, and
    * checks the bytes around the output too
    */
  private def check(block: Block): Unit =
    val in       = block.in.toArray
    val expected = block.out.toArray
    val n        = expected.length
    for fill <- Seq[Byte](0, 0x5a) do
      val src = Array.fill[Byte](7)(-1) ++ in ++ Array.fill[Byte](40)(-1)
      val out = Array.fill[Byte](n + 80)(fill)
      Lz4.decompressInto(src, 7, in.length, out, 13, n) shouldBe n
      sameBytes(out, 13, expected) shouldBe true
      out.take(13).forall(_ == fill) shouldBe true
      out.drop(13 + n).forall(_ == fill) shouldBe true
    // And with nothing after the input or the output
    sameBytes(Lz4.decompress(in, 0, in.length, n), 0, expected) shouldBe true
    // With room left in the output, so only the end of the input stops the fast loop
    val roomy = new Array[Byte](n + 100)
    Lz4.decompressInto(in, 0, in.length, roomy, 0, n + 100) shouldBe n
    sameBytes(roomy, 0, expected) shouldBe true

  /** Decoding must fail with CodecException, and write nothing outside the output */
  private def rejects(in: Array[Byte], limit: Int, message: String = ""): Unit =
    val src = in ++ Array.fill[Byte](40)(-1)
    val out = Array.fill[Byte](limit + 80)(0x5a)
    val e   = intercept[CodecException] {
      Lz4.decompressInto(src, 0, in.length, out, 13, limit)
    }
    e.getMessage shouldContain message
    out.take(13).forall(_ == 0x5a) shouldBe true
    out.drop(13 + limit).forall(_ == 0x5a) shouldBe true

  test("literal runs and matches of every short length") {
    for litLen <- 0 to 40 do
      val b = Block().seq(64, 64, 4)
      for matchLen <- 4 to 40 do
        b.seq(litLen, 8 + (litLen + matchLen) % 56, matchLen)
      check(b.end(0))
  }

  test("overlapping matches at every offset from 1 to 40 and every short length") {
    for offset <- 1 to 40 do
      val b = Block().end(0)
      b.in.clear()
      for matchLen <- 4 to 70 do
        b.seq(40, offset, matchLen)
        b.seq(2, offset, matchLen)
      check(b.end(50))
  }

  test("lengths around each extra length byte") {
    for n <- Seq(14, 15, 16, 17, 18, 19, 20, 268, 269, 270, 271, 524, 525, 526, 70000) do
      for offset <- Seq(1, 3, 7, 8, 9, 64) do
        check(Block().seq(64.max(n), offset, n.max(4)).end(5))
        check(Block().seq(64, offset, n.max(4)).seq(n, offset, 4).end(n))
  }

  test("blocks that end at each distance from the end of the output") {
    for tail <- 0 to 40 do
      check(Block().seq(40, 9, 12).seq(3, 20, 18).seq(4, 1, 30).end(tail))
      check(Block().end(tail))
  }

  test("random sequences decode into clean and dirty buffers") {
    for _ <- 0 until 100 do
      val b = Block()
      for _ <- 0 until rnd.nextInt(120) do
        b.randomSeq()
      check(b.end(rnd.nextInt(30)))
  }

  test("a block cut at any position never decodes to its full output") {
    val b = Block().seq(20, 8, 18)
    for _ <- 0 until 60 do
      b.randomSeq()
    val in       = b.end(12).in.toArray
    val n        = b.out.length
    val expected = b.out.toArray
    for
      cut <- 0 until in.length by step
      // Cut inside a longer array, and at the end of the array
      pad <- Seq(40, 0)
      // With and without room left in the output
      limit <- Seq(n, n + 100)
    do
      val src = in.take(cut) ++ Array.fill[Byte](pad)(-1)
      val out = Array.fill[Byte](limit + 80)(0x5a)
      // A cut right after a literal run leaves a valid, shorter block
      val decoded =
        try
          Lz4.decompressInto(src, 0, cut, out, 0, limit)
        catch
          case _: CodecException =>
            -1
      (decoded < n) shouldBe true
      if decoded > 0 then
        sameBytes(out, 0, expected.take(decoded)) shouldBe true
      out.drop(limit).forall(_ == 0x5a) shouldBe true
  }

  test("a block that doesn't fit its output limit is rejected at every limit") {
    val b = Block().seq(20, 8, 18)
    for _ <- 0 until 30 do
      b.seq(rnd.nextInt(6), 1 + rnd.nextInt(30), 4 + rnd.nextInt(40))
    val in = b.end(12).in.toArray
    for limit <- 0 until b.out.length by step do
      rejects(in, limit, "past the end of the")
  }

  test("a bad offset is rejected at every position, whatever the sequence's lengths") {
    for
      before   <- 0 to 20 by step
      litLen   <- Seq(0, 1, 4, 5, 14, 15, 30)
      matchLen <- Seq(4, 18, 19, 40)
      pastEnd  <- Seq(0, 1, 2)
      // More output after it, or the bad match in the block's last bytes
      tail <- Seq(0, 60)
    do
      val b = Block().seq(10, 8, 4)
      for i <- 0 until before do
        b.seq(i % 5, 8 + i % 4, 4 + i % 15)
      // Offset 0, one byte before the output's start, and two bytes before it
      val offset =
        if pastEnd == 0 then
          0
        else
          b.out.length + litLen + pastEnd
      b.raw(litLen, offset, matchLen)
      b.end(tail)
      rejects(b.in.toArray, b.out.length + matchLen, s"match offset ${offset} is out of range")
  }

  test("offsets up to 65535, with each token after them") {
    val b = Block().seq(66000, 65535, 18)
    for
      litLen   <- 0 to 15;
      matchLen <- 4 to 19
    do
      b.seq(litLen, 65535 - litLen * 16 - matchLen, 4 + (matchLen + litLen) % 16)
      b.seq(15 - litLen, 32768 + matchLen, matchLen)
    check(b.end(60))
  }

  test("input that ends inside a sequence is rejected, with the array or before its end") {
    for
      litLen  <- Seq(0, 4, 5, 14, 15, 40, 300)
      missing <- 1 to 3
      pad     <- Seq(0, 40)
    do
      val whole = Block().seq(40, 8, 18).seq(litLen, 9, 4).in.toArray
      val in    = whole.dropRight(missing)
      val out   = new Array[Byte](1000)
      // Dropping the offset leaves a valid block
      if missing != 2 then
        intercept[CodecException] {
          Lz4.decompressInto(in ++ Array.fill[Byte](pad)(-1), 0, in.length, out, 0, 1000)
        }
  }

  test("long matches at close and far offsets, with room after them and without") {
    for
      offset   <- Seq(31, 32, 33, 40, 63, 64, 500, 511, 512, 513, 600, 1000)
      matchLen <- Seq(20, 31, 32, 33, 64, 65, 500, 511, 512, 513, 600)
      tail     <- Seq(0, 20, 60)
    do
      check(Block().seq(1000, offset, matchLen).end(tail))
  }

  test("a long literal run ends at or past the output limit") {
    for
      offset   <- 1 to 9
      matchLen <- 4 to 12
    do
      check(Block().seq(10, 8, 18).seq(200, offset, matchLen).end(0))
    val b  = Block().seq(10, 8, 18).seq(200, 9, 4)
    val in = b.end(5).in.toArray
    for limit <- 28 until b.out.length do
      rejects(in, limit, "past the end of the")
  }

  test("a match that ends the block is rejected") {
    for litLen <- Seq(0, 4, 30) do
      val b = Block().seq(40, 8, 4).seq(litLen, 9, 300)
      rejects(b.in.toArray, b.out.length)
      rejects(b.in.toArray, b.out.length + 100)
  }

  test("lengths that overflow an Int are rejected") {
    // 15 + 255 * 8421504 + 109 is Int.MaxValue - 3, which overflows when a match adds 4
    val extra = Array.fill[Byte](8421504)(-1) :+ 109.toByte
    val over  = Array.fill[Byte](8421505)(-1) :+ 109.toByte
    val tail  = Array.fill[Byte](40)(0)
    for lengths <- Seq(extra, over) do
      rejects(Array[Byte](0x1f, 7, 1, 0) ++ lengths ++ tail, 100)
      rejects(Array[Byte](0xf0.toByte) ++ lengths ++ tail, 100)
  }

end Lz4DecodeTest
