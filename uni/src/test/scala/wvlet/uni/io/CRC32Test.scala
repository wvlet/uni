package wvlet.uni.io

import wvlet.uni.test.UniTest

class CRC32Test extends UniTest:
  // One bit at a time, straight from the definition
  private def reference(data: Array[Byte], offset: Int, length: Int): Int =
    var crc = 0xffffffff
    for i <- offset until offset + length do
      crc ^= data(i) & 0xff
      for _ <- 0 until 8 do
        crc = (crc >>> 1) ^ (0xedb88320 & -(crc & 1))
    crc ^ 0xffffffff

  test("match the standard check values") {
    CRC32.compute(Array.emptyByteArray) shouldBe 0
    CRC32.compute("123456789".getBytes("UTF-8")) shouldBe 0xcbf43926
    TableCRC32.compute("123456789".getBytes("UTF-8"), 0, 9) shouldBe 0xcbf43926
  }

  test("match the definition at every alignment and length") {
    val data = Array.tabulate[Byte](1200)(i => (i * 131 + (i >>> 3)).toByte)
    for
      offset <- 0 to 9
      length <- (0 to 40) ++ Seq(255, 256, 257, 1000, 1190)
    do
      val expected = reference(data, offset, length)
      CRC32.compute(data, offset, length) shouldBe expected
      TableCRC32.compute(data, offset, length) shouldBe expected
  }

end CRC32Test
