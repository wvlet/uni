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
package wvlet.uni.msgpack.spi

import wvlet.uni.msgpack.impl.ByteArrayBuffer
import wvlet.uni.msgpack.spi.Value.*
import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

/**
  * MessagePack from an untrusted source: nesting, declared lengths, and skips fail with
  * MessageException instead of overflowing the stack, reserving huge arrays, or moving backwards.
  */
class HostileInputTest extends UniTest:

  private def nested(depth: Int): Array[Byte] = Array.fill(depth)(0x91.toByte) :+ 0xc0.toByte

  private def cursor(bytes: Array[Byte]): ReadCursor = ReadCursor(
    ByteArrayBuffer.fromArray(bytes, 0, bytes.length),
    0
  )

  test("deep nesting fails with TOO_DEEP_NESTING") {
    val deep = nested(100_000)
    intercept[MessageException](MessagePack.newUnpacker(deep).unpackValue).errorCode shouldBe
      ErrorCode.TOO_DEEP_NESTING
    intercept[MessageException](MsgPackJson.toJson(MessagePack.newUnpacker(deep)))
      .errorCode shouldBe ErrorCode.TOO_DEEP_NESTING
    intercept[MessageException](JsonByteWriter().toJsonBytes(MessagePack.newUnpacker(deep)))
      .errorCode shouldBe ErrorCode.TOO_DEEP_NESTING
    // Maps nest too: {nil: {nil: ...}}
    val maps = Array.fill(100_000)(Array(0x81.toByte, 0xc0.toByte)).flatten :+ 0xc0.toByte
    intercept[MessageException](MessagePack.newUnpacker(maps).unpackValue).errorCode shouldBe
      ErrorCode.TOO_DEEP_NESTING
  }

  test("nesting up to the limit reads") {
    val limit = MessageException.MaxNestingDepth
    MessagePack.newUnpacker(nested(limit)).unpackValue shouldMatch { case _: ArrayValue =>
    }
    MsgPackJson.toJson(MessagePack.newUnpacker(nested(limit))) shouldBe
      "[" * limit + "null" + "]" * limit
    intercept[MessageException](MessagePack.newUnpacker(nested(limit + 1)).unpackValue)
  }

  test("a declared array length doesn't reserve memory the bytes can't fill") {
    // ARRAY32 of Int.MaxValue elements with no elements after it
    val bytes = Array(0xdd, 0x7f, 0xff, 0xff, 0xff).map(_.toByte)
    intercept[InsufficientBufferException](MessagePack.newUnpacker(bytes).unpackValue)
  }

  test("a declared string length doesn't reserve memory the bytes can't fill") {
    // STR32 of Int.MaxValue - 2 bytes with no bytes after it. With two quotes added, that is more
    // than the largest array of the JVM
    val bytes = Array(0xdb, 0x7f, 0xff, 0xff, 0xfd).map(_.toByte)
    intercept[InsufficientBufferException](MsgPackJson.toJson(MessagePack.newUnpacker(bytes)))
    intercept[InsufficientBufferException](
      JsonByteWriter().toJsonBytes(MessagePack.newUnpacker(bytes))
    )
  }

  test("skipping a huge ext or map fails instead of moving backwards") {
    // EXT32 of Int.MaxValue bytes: length + 1 overflowed to Int.MinValue before
    val ext = Array(0xc9, 0x7f, 0xff, 0xff, 0xff, 0x01).map(_.toByte)
    intercept[InsufficientBufferException](OffsetUnpacker.skipValue(cursor(ext)))
    // MAP32 of Int.MaxValue entries: twice the count overflowed and ended the skip early
    val map = Array(0xdf, 0x7f, 0xff, 0xff, 0xff, 0xc0).map(_.toByte)
    intercept[InsufficientBufferException](OffsetUnpacker.skipValue(cursor(map)))
    intercept[InsufficientBufferException](cursor(Array[Byte](1, 2)).skipBytes(-1))
    intercept[InsufficientBufferException](cursor(Array[Byte](1, 2)).skipBytes(3))
  }

  private val valueGen: Gen[Value] =
    val leaf: Gen[Value] = Gen.oneOfGen(
      Gen.const(NilValue),
      Gen.oneOf(true, false).map(BooleanValue(_)),
      Gen.chooseNum(Long.MinValue, Long.MaxValue).map(LongValue(_)),
      Gen.alphaNumStr.map(StringValue(_)),
      Gen.listOf(Gen.chooseNum(-128, 127)).map(b => BinaryValue(b.map(_.toByte).toArray))
    )
    Gen.recursive(leaf, maxDepth = 6) { inner =>
      Gen.oneOfGen(
        Gen.listOf(inner).map(xs => ArrayValue(xs.toIndexedSeq)),
        Gen
          .listOf(Gen.alphaStr.zip(inner))
          .map(kvs => MapValue(kvs.map((k, v) => (StringValue(k): Value) -> v).toMap))
      )
    }

  private def pack(v: Value): Array[Byte] =
    val p = MessagePack.newPacker()
    p.packValue(v)
    p.toByteArray

  test("packed values read back, and a skip consumes exactly their bytes") {
    forAll(valueGen) { (v: Value) =>
      val bytes = pack(v) :+ 0xc0.toByte
      // JSON text compares binary values by content
      MessagePack.newUnpacker(bytes).unpackValue.toJson shouldBe v.toJson
      val c = cursor(bytes)
      OffsetUnpacker.skipValue(c)
      c.lastReadLength shouldBe bytes.length - 1
    }
  }

  test("random prefixes before a valid value fail with MessageException only") {
    forAll(Gen.listOf(Gen.chooseNum(-128, 127)).zip(valueGen)) { (prefix: List[Int], v: Value) =>
      val bytes = prefix.map(_.toByte).toArray ++ pack(v)
      try
        val u = MessagePack.newUnpacker(bytes)
        while u.hasNext do
          u.unpackValue
      catch
        case _: MessageException =>
      try
        OffsetUnpacker.skipValue(cursor(bytes), 4)
      catch
        case _: MessageException =>
    }
  }

end HostileInputTest
