package wvlet.uni.io.codec

import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.Gzip
import wvlet.uni.test.UniTest

/**
  * Compressed bytes from an untrusted file must not make a decoder allocate far more than they can
  * encode, run for long on little input, or touch memory outside the given range. Each test feeds
  * the input that used to do so.
  */
class CodecLimitTest extends UniTest:
  FileSystemInit.init()
  import CodecTestData.*

  private def varint(v: Long): Array[Byte] =
    val out = Array.newBuilder[Byte]
    var x   = v
    while x >= 0x80 do
      out += ((x & 0x7f) | 0x80).toByte
      x >>>= 7
    out += x.toByte
    out.result()

  test("Snappy rejects a length preamble its bytes cannot encode, before allocating") {
    val src = varint(Int.MaxValue.toLong) ++ Array.fill[Byte](5)(0)
    intercept[CodecException] {
      Snappy.decompress(src, 0, src.length, Int.MaxValue)
    }
    intercept[CodecException] {
      Snappy.decode(src, 0, src.length, Int.MaxValue)
    }
  }

  test("Snappy rejects a negative expected size") {
    val src = varint(1) ++ Array[Byte](0, 'a'.toByte)
    intercept[CodecException] {
      Snappy.decompress(src, 0, src.length, -1)
    }
  }

  test("LZ4 rejects a size its bytes cannot encode, before allocating") {
    val src = Array.fill[Byte](10)(0x1f)
    intercept[CodecException] {
      Lz4.decompress(src, 0, src.length, Int.MaxValue)
    }
  }

  test("zstd rejects a size past its 32768:1 bound, before allocating") {
    val src = file("small.3.zst")
    intercept[CodecException] {
      Zstd.decompress(src, 0, src.length, Int.MaxValue)
    }
  }

  test("zstd grows its output for a large declared size, and still checks it exactly") {
    val src   = file("mixed.3.zst")
    val input = inputs.toMap.apply("mixed")()
    // Within the format's ratio, but past what the frames decode to
    val claimed = 2 * DecodeBounds.EagerAllocation + 1
    intercept[CodecException] {
      Zstd.decompress(src, 0, src.length, claimed)
    }
    Zstd.decompress(src, 0, src.length, input.length) shouldBe input
  }

  test("Brotli grows its output instead of allocating the declared size") {
    val src = file("small.q5.br")
    // A 2 GiB claim used to allocate 2 GiB up front
    intercept[CodecException] {
      Brotli.decompress(src, 0, src.length, Int.MaxValue - 8)
    }
  }

  test("Brotli decodes output past the eager allocation size") {
    val expected = Array.fill(3000000)('x'.toByte)
    for name <- Seq("x3m.q1.br", "x3m.q11.br") do
      val src = file(name)
      Brotli.decompress(src, 0, src.length, expected.length) shouldBe expected
      intercept[CodecException] {
        Brotli.decompress(src, 0, src.length, expected.length - 1)
      }
  }

  // An empty gzip member: header, a fixed-code block with only the end code, and the trailer
  private val emptyMember = Array[Int](
    0x1f, 0x8b, 8, 0, 0, 0, 0, 0, 0, 0xff, 0x03, 0x00, 0, 0, 0, 0, 0, 0, 0, 0
  ).map(_.toByte)

  test("gzip decodes many empty members without a buffer for each") {
    val n   = 50000
    val src = Array.concat(Seq.fill(n)(emptyMember)*)
    // The old decoder allocated `sizeHint` bytes per member: 50,000 x 8 MB here
    Inflate.gunzip(src, src.length * 8).length shouldBe 0
  }

  test("gzip stops at maxSize instead of decoding everything first") {
    val zeros = file("repeat.gz")
    intercept[CodecSizeLimitException] {
      Inflate.gunzip(zeros, 0, 1000)
    }
    Inflate.gunzip(zeros, 0, 300000).length shouldBe 300000
  }

  /** Packs DEFLATE bits: `(value, count, msbFirst)`, the latter for Huffman codes */
  private def deflateBits(fields: (Int, Int, Boolean)*): Array[Byte] =
    val out  = Array.newBuilder[Byte]
    var cur  = 0
    var used = 0
    for (v, n, msbFirst) <- fields do
      for i <- 0 until n do
        val bit =
          if msbFirst then
            (v >>> (n - 1 - i)) & 1
          else
            (v >>> i) & 1
        cur |= bit << used
        used += 1
        if used == 8 then
          out += cur.toByte
          cur = 0
          used = 0
    if used > 0 then
      out += cur.toByte
    out.result()

  test("gzip back-references cannot reach into an earlier member's output") {
    // Final fixed-code block: length 3 at distance 1 as its first symbol, then the end code
    val block = deflateBits(
      (1, 1, false),
      (1, 2, false),
      (1, 7, true), // length code 257: 3 bytes
      (0, 5, true), // distance code 0: 1 byte back
      (0, 7, true)  // end of block
    )
    val member = emptyMember.take(10) ++ block ++ Array.fill[Byte](8)(0)
    intercept[CodecException] {
      Inflate.gunzip(file("small.gz") ++ member, 0)
    }
  }

  test("raw DEFLATE stops at maxSize") {
    val gz  = file("repeat.gz")
    val raw = gz.slice(10, gz.length - 8)
    intercept[CodecSizeLimitException] {
      Inflate.inflate(raw, 0, raw.length, 16, 4096)
    }
    Inflate.inflate(raw, 0, raw.length, 16).length shouldBe 300000
  }

  test("Gzip.decompress stops at maxSize on every platform") {
    if !wvlet.uni.io.FileSystem.isBrowser then
      val gz = file("repeat.gz")
      intercept[java.io.IOException] {
        Gzip.decompress(gz, 1000)
      }
      Gzip.decompress(gz, 300000).length shouldBe 300000
  }

  // An LZ4 frame with a 4 MiB block maximum and one compressed block of 64 bytes
  private lazy val tinyFrame: Array[Byte] =
    val data  = Array.fill(64)('a'.toByte)
    val block = Lz4Compressor.compress(data, data.length)
    val size  = block.length
    Array[Byte](0x04, 0x22, 0x4d, 0x18, 0x40, 0x70, 0) ++
      Array(size.toByte, (size >>> 8).toByte, (size >>> 16).toByte, (size >>> 24).toByte) ++
      block ++ Array[Byte](0, 0, 0, 0)

  test("LZ4 frames share one block buffer") {
    val n   = 20000
    val src = Array.concat(Seq.fill(n)(tinyFrame)*)
    // The old decoder allocated a 4 MiB block for each frame: 80 GB here
    Lz4Frame.decompress(src, 0, src.length, n * 64) shouldBe Array.fill(n * 64)('a'.toByte)
  }

  test("LZ4 frames stop as soon as they pass the expected size") {
    val src = tinyFrame ++ tinyFrame ++ tinyFrame
    intercept[CodecException] {
      Lz4Frame.decompress(src, 0, src.length, 64)
    }
    intercept[CodecException] {
      Lz4Frame.decompress(src, 0, src.length, Int.MaxValue)
    }
  }

  test("decoders reject input ranges outside the array, whatever the sum overflows to") {
    val src = file("small.3.zst")
    val out = new Array[Byte](16)
    intercept[IndexOutOfBoundsException] {
      Zstd.decompressInto(src, 2, Int.MaxValue, out, 5)
    }
    intercept[IndexOutOfBoundsException] {
      Snappy.decodeInto(src, 1, Int.MaxValue, out, 5)
    }
    intercept[IndexOutOfBoundsException] {
      Lz4.decompressInto(src, 0, src.length, out, 8, Int.MaxValue)
    }
    intercept[IndexOutOfBoundsException] {
      Inflate.inflate(src, -1, 3, 16)
    }
    intercept[IndexOutOfBoundsException] {
      Lz4Frame.decompress(src, Int.MaxValue, 2, 5)
    }
  }

end CodecLimitTest
