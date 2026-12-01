package wvlet.uni.io.codec

import wvlet.uni.test.UniTest

class XXHash64Test extends UniTest:
  // Frame checksums that the zstd command wrote for inputs of 0 to 69 bytes, which cover every
  // tail length with and without 32-byte stripes
  private val expected: Array[Int] = Array(
    0x51d8e999, 0x639c4cb6, 0xe3b05e99, 0x601d4f27, 0xf1ae4d95, 0x1f68f273, 0x1449561e, 0x0496c04e,
    0x21f3e21a, 0x75257b66, 0x474903ff, 0x443a2d5a, 0x66039e64, 0x7bb13c7a, 0x0a97d46f, 0xb00e8d29,
    0x99721174, 0x2b272ad6, 0x75a43c96, 0x26258cea, 0x8d2d838d, 0xd78f8827, 0xdefc3911, 0x5d7c06f8,
    0x57e1565e, 0x854b47a5, 0x9da33210, 0xe95cbbbc, 0x1446f7e5, 0x1a84dbdb, 0x1f080751, 0xe519a4ae,
    0xda790b2d, 0x0475a832, 0x7fd5fe4e, 0x5b64555b, 0x24fb3cfa, 0x90502101, 0xa9cd1bab, 0xb53c1210,
    0xeea85c2d, 0xf81a6a9d, 0xa01c7118, 0x3964bb63, 0xe6f588d3, 0x5fa58a61, 0x679a3b30, 0x22942dda,
    0x7a06c116, 0x0e0e88a1, 0xdc674cb9, 0xcaf89aa3, 0x6e120e53, 0x31f40746, 0x6f37bce2, 0x214e51ff,
    0x1550cf3b, 0x75796217, 0x18108a75, 0x77e2e240, 0xfa33d5a4, 0x63934e01, 0xc6b9173f, 0xcf95b28a,
    0xbf32befc, 0xa595cfb8, 0xab6cf0fb, 0xfea9135e, 0x6a463143, 0xb04ed270
  )

  test("match the checksums of the zstd command") {
    for n <- expected.indices do
      val in = Array.tabulate(n + 3)(i => ((i - 3) * 37 + 11).toByte)
      (n, XXHash64.hash(in, 3, n).toInt) shouldBe (n, expected(n))
  }

end XXHash64Test
