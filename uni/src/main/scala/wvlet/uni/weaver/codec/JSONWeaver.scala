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
package wvlet.uni.weaver.codec

import wvlet.uni.json.JSON
import wvlet.uni.json.Json
import wvlet.uni.json.JSON.*
import wvlet.uni.msgpack.spi.*
import wvlet.uni.msgpack.spi.Value.TimestampValue
import wvlet.uni.weaver.Weaver
import wvlet.uni.weaver.WeaverConfig
import wvlet.uni.weaver.WeaverContext

/**
  * Codec for JSON values. Internally, JSON String is converted to MessagePack
  */
object JSONWeaver extends Weaver[String]:
  override def pack(p: Packer, json: String, config: WeaverConfig): Unit =
    val msgpack = MessagePack.fromJSON(json)
    p.writePayload(msgpack)

  private def toMsgPack(jsonValue: JSONValue, config: WeaverConfig): Array[Byte] =
    val packer = MessagePack.newPacker()
    packJsonValue(packer, jsonValue, config)
    packer.toByteArray

  def packJsonValue(p: Packer, v: JSONValue, config: WeaverConfig): Unit =
    import wvlet.uni.json.JSON.*
    v match
      case JSONObject(map) =>
        p.packMapHeader(map.size)
        for (k: String, v: JSONValue) <- map do
          p.packString(k)
          packJsonValue(p, v, config)
      case JSONArray(arr) =>
        val len = arr.size
        p.packArrayHeader(len)
        arr.foreach {
          packJsonValue(p, _, config)
        }
      case JSONString(s) =>
        p.packString(s)
      case _: JSONNull =>
        p.packNil
      case JSONBoolean(v) =>
        p.packBoolean(v)
      case JSONDouble(v) =>
        p.packDouble(v)
      case JSONLong(l) =>
        p.packLong(l)
      case null =>
        throw new IllegalArgumentException(s"Unexpected json input: null")

  override def unpack(u: Unpacker, context: WeaverContext): Unit = context.setString(
    MsgPackJson.toJson(u)
  )

  // The whole input is one value, so size the JSON builder from it (see MsgPackJson.toJson)
  override def unweave(msgpack: MsgPack, config: WeaverConfig): String = MsgPackJson.toJson(
    MessagePack.newUnpacker(msgpack),
    msgpack.length + msgpack.length / 4 + 16
  )

end JSONWeaver

object RawJSONWeaver extends Weaver[Json]:
  override def pack(p: Packer, v: Json, config: WeaverConfig): Unit = JSONWeaver.pack(p, v, config)
  override def unpack(u: Unpacker, context: WeaverContext): Unit    = JSONWeaver.unpack(u, context)

/**
  * Codec for JSONValue
  */
object JSONValueWeaver extends Weaver[JSONValue]:
  override def pack(p: Packer, v: JSONValue, config: WeaverConfig): Unit =
    if v == null then
      p.packNil
    else
      JSONWeaver.packJsonValue(p, v, config)

  def unpackJson(u: Unpacker): JSONValue = unpackJson(u, 0)

  private[codec] def unpackJson(u: Unpacker, depth: Int): JSONValue =
    u.getNextValueType match
      case ValueType.NIL =>
        u.unpackNil
        JSONNull()
      case ValueType.STRING =>
        JSONString(u.unpackString)
      case ValueType.FLOAT =>
        JSONDouble(u.unpackDouble)
      case ValueType.INTEGER =>
        JSONLong(u.unpackLong)
      case ValueType.BOOLEAN =>
        JSONBoolean(u.unpackBoolean)
      case ValueType.EXTENSION =>
        u.unpackValue match
          case v: TimestampValue =>
            JSONString(v.toRawString)
          case other =>
            JSONString(other.toString)
      case ValueType.BINARY =>
        JSONString(u.unpackValue.toJson)
      case ValueType.ARRAY =>
        WeaverContext.checkDepth(depth)
        val len = u.unpackArrayHeader
        val b   = IndexedSeq.newBuilder[JSONValue]
        for i <- 0 until len do
          b += unpackJson(u, depth + 1)
        JSONArray(b.result())
      case ValueType.MAP =>
        WeaverContext.checkDepth(depth)
        val len = u.unpackMapHeader
        val b   = Seq.newBuilder[(String, JSONValue)]
        for i <- 0 until len
        yield
          val key = u.unpackString
          b += key -> unpackJson(u, depth + 1)
        JSONObject(b.result())

  override def unpack(u: Unpacker, context: WeaverContext): Unit =
    val jsonValue = unpackJson(u, context.depth)
    context.setObject(jsonValue)

end JSONValueWeaver

/**
  * Codecs for fields declared as a JSON object or array rather than as any JSONValue
  */
private[weaver] object JSONValueWeavers:
  val jsonObjectWeaver: Weaver[JSONObject] =
    narrow("a JSON object") { case o: JSONObject =>
      o
    }

  val jsonArrayWeaver: Weaver[JSONArray] =
    narrow("a JSON array") { case a: JSONArray =>
      a
    }

  private def narrow[A <: JSONValue](
      expected: String
  )(select: PartialFunction[JSONValue, A]): Weaver[A] =
    new Weaver[A]:
      override def pack(p: Packer, v: A, config: WeaverConfig): Unit = JSONValueWeaver.pack(
        p,
        v,
        config
      )
      override def unpack(u: Unpacker, context: WeaverContext): Unit =
        JSONValueWeaver.unpackJson(u, context.depth) match
          case _: JSONNull =>
            context.setNull
          case v if select.isDefinedAt(v) =>
            context.setObject(select(v))
          case _ =>
            context.setError(IllegalArgumentException(s"Expected ${expected}"))

end JSONValueWeavers
