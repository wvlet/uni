/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.http.rpc

import wvlet.uni.http.{HttpErrorCode, HttpException}
import wvlet.uni.msgpack.spi.{ErrorCode, MessageException, MessagePack}
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets

class RPCFrameTest extends UniTest:

  override protected def fuzzConfig = super
    .fuzzConfig
    .withIterations(
      if isScalaNative then
        300
      else
        2000
    )

  private val bytesWeaver = summon[Weaver[Array[Byte]]].asInstanceOf[Weaver[Any]]

  private def value(size: Int): Array[Byte] = RPCFrame.encodeValue(
    bytesWeaver,
    Array.tabulate(size)(_.toByte)
  )

  private def frame(kind: Int, length: Int, payload: Int*): Array[Byte] =
    Array[Byte](
      kind.toByte,
      (length >>> 24).toByte,
      (length >>> 16).toByte,
      (length >>> 8).toByte,
      length.toByte
    ) ++ payload.map(_.toByte)

  /** What a body decodes to, including how it ends, as text */
  private def decode(body: Array[Byte], readSize: Int, limit: Int = 1024): Seq[String] =
    val decoder                   = RPCFrameDecoder(limit)
    def show(f: RPCFrame): String =
      f match
        case RPCFrame.Value(b) =>
          s"value ${b.map(x => f"${x & 0xff}%02x").mkString}"
        case RPCFrame.Error(b) =>
          s"error ${String(b, StandardCharsets.UTF_8)}"
        case RPCFrame.End =>
          "end"
        case RPCFrame.Invalid(e) =>
          s"invalid ${e.getMessage}"
    val frames = body.grouped(readSize).flatMap(decoder.feed).map(show).toList
    // A client stops at the first invalid frame
    val upToInvalid =
      frames.indexWhere(_.startsWith("invalid")) match
        case -1 =>
          frames
        case i =>
          frames.take(i + 1)
    upToInvalid ++ decoder.finish().map(_ => "cut")

  test("Array[Byte] travels as raw binary") {
    // Header, then bin16 of 1000 bytes with its own 3-byte header
    value(1000).length shouldBe RPCFrame.HeaderSize + 3 + 1000
  }

  test("frames decode the same for every read size") {
    val body = value(3) ++ value(0) ++ RPCFrame.encodeValue(bytesWeaver, null) ++ RPCFrame.encodeEnd
    val expected = Seq("value c403000102", "value c400", "value c0", "end")
    for size <- Seq(1, 2, 5, 7, body.length) do
      decode(body, size) shouldBe expected
  }

  test("a body without its last frame was cut") {
    val body = value(3) ++ RPCFrame.encodeEnd
    for n <- 0 until body.length do
      decode(body.take(n), 4).last shouldBe "cut"
    decode(body, 4).last shouldBe "end"
    decode(RPCFrame.encodeError("{}".getBytes(StandardCharsets.UTF_8)), 4) shouldBe Seq("error {}")
  }

  test("refuse malformed frames") {
    for body <- Seq(frame(0, 0), frame(4, 0), frame(RPCFrame.EndKind, 1, 0)) do
      decode(body, 100) shouldBe Seq("invalid The RPC stream has a malformed frame")
    decode(RPCFrame.encodeEnd ++ value(1), 100) shouldBe
      Seq("end", "invalid The RPC stream has data after its last frame")
  }

  test("refuse a value over the limit from its header") {
    for length <- Seq(1025, Int.MaxValue, -1) do
      val decoded = decode(frame(RPCFrame.ValueKind, length), 100)
      decoded.size shouldBe 1
      decoded.head shouldContain s"${length & 0xffffffffL} bytes, over the limit of 1024 bytes"
      decoded.head shouldContain "withMaxStreamValueBytes"
    RPCFrameDecoder(10).feed(frame(RPCFrame.ValueKind, 11)) shouldMatch {
      case Seq(RPCFrame.Invalid(e: HttpException)) =>
        e.errorCode shouldBe HttpErrorCode.InvalidResponse
    }
    // Exactly at the limit
    decode(value(1021), 100, limit = 1024).last shouldBe "cut"
  }

  test("check the nesting depth of arrays and maps") {
    val max = MessageException.MaxNestingDepth
    // Arrays of [nil, ...] and maps of {nil: ...}
    def nested(opening: Seq[Int], depth: Int): Array[Byte] =
      (Seq.fill(depth)(opening).flatten :+ 0xc0).map(_.toByte).toArray
    for opening <- Seq(Seq(0x91), Seq(0x92, 0xc0), Seq(0x81, 0xc0)) do
      MessagePack.checkNestingDepth(nested(opening, max))
      intercept[MessageException] {
        MessagePack.checkNestingDepth(nested(opening, max + 1))
      }.errorCode shouldBe ErrorCode.TOO_DEEP_NESTING
    // Many values side by side are not deep
    MessagePack.checkNestingDepth(Weaver.weave(Seq.fill(2000)(Seq(1, 2))))
  }

  test("any bytes decode the same for every read size") {
    fuzz("rpc-frame-decode").withSeedBytes(
      value(3) ++ RPCFrame.encodeEnd,
      value(40) ++ RPCFrame.encodeError("{}".getBytes(StandardCharsets.UTF_8)),
      frame(RPCFrame.ValueKind, Int.MaxValue, 1, 2)
    ) { bytes =>
      if bytes.nonEmpty then
        val whole = decode(bytes, bytes.length, limit = 32)
        for size <- Seq(1, 3, 7) do
          decode(bytes, size, limit = 32) shouldBe whole
    }
  }

end RPCFrameTest
