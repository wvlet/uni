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

import java.io.InputStream
import java.io.OutputStream

import wvlet.uni.json.JSON
import wvlet.uni.json.JSONScanner
import wvlet.uni.json.JSONSource
import wvlet.uni.msgpack.json.NestedMessagePackBuilder
import wvlet.uni.msgpack.json.StreamMessagePackBuilder

/**
  */
object MessagePack:
  def newPacker(): BufferPacker                   = Compat.newBufferPacker
  def newUnpacker(msgpack: Array[Byte]): Unpacker = Compat.newUnpacker(msgpack)
  def newUnpacker(msgpack: Array[Byte], offset: Int, len: Int): Unpacker = Compat.newUnpacker(
    msgpack,
    offset,
    len
  )

  /**
    * Fail if the first value of `msgpack` nests deeper than `MessageException.MaxNestingDepth`.
    * Weavers recurse into nested values without a limit, so check bytes from an untrusted peer
    * before decoding them: a `StackOverflowError` escapes `NonFatal`.
    */
  private[uni] def checkNestingDepth(msgpack: Array[Byte]): Unit =
    // Each level takes at least one byte
    if msgpack.length > MessageException.MaxNestingDepth then
      val unpacker = newUnpacker(msgpack)
      // The values left to read at each open level
      val remaining = new Array[Long](MessageException.MaxNestingDepth + 1)
      var depth     = 0
      remaining(0) = 1

      def open(size: Long): Unit =
        if depth >= MessageException.MaxNestingDepth then
          throw MessageException.tooDeep()
        depth += 1
        remaining(depth) = size

      while depth >= 0 do
        if remaining(depth) == 0 then
          depth -= 1
        else
          remaining(depth) -= 1
          unpacker.getNextValueType match
            case ValueType.ARRAY =>
              open(unpacker.unpackArrayHeader.toLong)
            case ValueType.MAP =>
              open(unpacker.unpackMapHeader * 2L)
            case _ =>
              unpacker.skipValue

  end checkNestingDepth

  def fromJSON(json: String): MsgPack           = fromJSON(JSONSource.fromString(json))
  def fromJSON(jsonBytes: Array[Byte]): MsgPack = fromJSON(JSONSource.fromBytes(jsonBytes))
  def fromJSON(json: JSONSource): MsgPack       =
    val context = new StreamMessagePackBuilder()
    JSONScanner.scanAny(json, context)
    context.result

end MessagePack
