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

  test("match the one-shot CRC when fed in pieces") {
    val data = Array.tabulate[Byte](3000)(i => (i * 131 + (i >>> 3)).toByte)
    val crc  = CRC32()
    for split <- Seq(0, 1, 7, 255, 256, 257, 1000, 2999, 3000) do
      crc.reset()
      crc.update(data, 0, split).update(data, split, data.length - split)
      crc.value shouldBe reference(data, 0, data.length)
  }

  test("match the one-shot CRC over many small and large updates") {
    val data = Array.tabulate[Byte](5000)(i => (i * 7 + 3).toByte)
    val crc  = CRC32()
    var pos  = 0
    var step = 1
    while pos < data.length do
      val n = math.min(step, data.length - pos)
      crc.update(data, pos, n)
      pos += n
      step = step * 3 + 1
    crc.value shouldBe CRC32.compute(data)
  }

  test("start from zero and after reset") {
    val crc = CRC32()
    crc.value shouldBe 0
    crc.update("123456789".getBytes("UTF-8"))
    crc.value shouldBe 0xcbf43926
    crc.reset()
    crc.value shouldBe 0
    crc.update(Array.emptyByteArray).value shouldBe 0
  }

  test("reject a slice outside the array") {
    intercept[IndexOutOfBoundsException] {
      CRC32().update(new Array[Byte](4), 2, 3)
    }
  }

  test("continue a table CRC from a previous value") {
    val data = Array.tabulate[Byte](100)(i => (i * 13).toByte)
    TableCRC32.update(TableCRC32.compute(data, 0, 40), data, 40, 60) shouldBe
      reference(data, 0, 100)
  }

end CRC32Test
