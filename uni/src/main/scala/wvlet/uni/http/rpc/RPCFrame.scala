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
import wvlet.uni.weaver.{Weaver, WeaverConfig}

import scala.collection.mutable.ListBuffer

/**
  * One frame of a streaming RPC response of type `application/x-uni-rpc-stream`.
  *
  * On the wire, a frame is a 1-byte kind, the payload length as a 4-byte big-endian integer, and
  * the payload:
  *
  *   - kind 1, value: one value in MessagePack, with `Array[Byte]` as raw binary
  *   - kind 2, error: the UTF-8 JSON of an RPC error response. It is the last frame
  *   - kind 3, end: an empty payload. It is the last frame
  *
  * A body that stops without an error or end frame was cut. An incompatible change to this format
  * needs a new media type, as peers of different versions talk to each other.
  */
private[rpc] enum RPCFrame:
  case Value(msgpack: Array[Byte])
  case Error(json: Array[Byte])
  case End

  /** The stream broke the format or the size limit; nothing after this point can be read */
  case Invalid(error: HttpException)

private[rpc] object RPCFrame:
  final val HeaderSize = 5

  final val ValueKind = 1
  final val ErrorKind = 2
  final val EndKind   = 3

  def encodeValue(
      weaver: Weaver[Any],
      value: Any,
      config: WeaverConfig = WeaverConfig()
  ): Array[Byte] =
    if value == null || value == () then
      // MessagePack nil
      encode(ValueKind, Array(0xc0.toByte))
    else
      fillHeader(
        weaver.toMsgPackWithHeader(value, HeaderSize, config.withPackBytesAsBinary(true)),
        ValueKind
      )

  def encodeError(json: Array[Byte]): Array[Byte] = encode(ErrorKind, json)

  def isError(frame: Array[Byte]): Boolean = frame(0) == ErrorKind

  def encodeEnd: Array[Byte] = encode(EndKind, Array.emptyByteArray)

  private def encode(kind: Int, payload: Array[Byte]): Array[Byte] =
    val frame = new Array[Byte](Math.addExact(HeaderSize, payload.length))
    System.arraycopy(payload, 0, frame, HeaderSize, payload.length)
    fillHeader(frame, kind)

  private def fillHeader(frame: Array[Byte], kind: Int): Array[Byte] =
    val length = frame.length - HeaderSize
    frame(0) = kind.toByte
    frame(1) = (length >>> 24).toByte
    frame(2) = (length >>> 16).toByte
    frame(3) = (length >>> 8).toByte
    frame(4) = length.toByte
    frame

end RPCFrame

/**
  * Reads [[RPCFrame]]s from a response body that arrives in chunks of any size.
  *
  * The server may be untrusted: a payload over `maxPayloadBytes` is refused from its header, and a
  * declared length reserves no memory before the bytes arrive.
  */
private[rpc] class RPCFrameDecoder(maxPayloadBytes: Int):
  import RPCFrame.*

  private val header        = new Array[Byte](HeaderSize)
  private var headerSize    = 0
  private var payload       = Array.emptyByteArray
  private var payloadSize   = 0
  private var payloadLength = 0
  private var ended         = false

  /** An error or end frame was read, or the stream is invalid */
  def isEnded: Boolean = ended

  /** The frames completed by `chunk`. An `Invalid` one is the last. */
  def feed(chunk: Array[Byte]): Seq[RPCFrame] =
    val frames = ListBuffer.empty[RPCFrame]
    var pos    = 0
    var valid  = true
    while valid && pos < chunk.length do
      if ended then
        frames += invalid("has data after its last frame")
      else if headerSize < HeaderSize then
        val n = math.min(HeaderSize - headerSize, chunk.length - pos)
        System.arraycopy(chunk, pos, header, headerSize, n)
        headerSize += n
        pos += n
        if headerSize == HeaderSize then
          readHeader().foreach(frames += _)
      else
        val n = math.min(payloadLength - payloadSize, chunk.length - pos)
        append(chunk, pos, n)
        pos += n
      if headerSize == HeaderSize && payloadSize == payloadLength && !ended then
        frames += readPayload()
      valid = !frames.lastOption.exists(_.isInstanceOf[Invalid])
    frames.toList

  end feed

  /** The error of a body that ended here, unless its last frame was read. */
  def finish(): Option[HttpException] =
    if ended then
      None
    else
      ended = true
      Some(HttpException.connectionFailed("The RPC stream was cut before its end"))

  private def invalid(problem: String): RPCFrame =
    ended = true
    Invalid(HttpException(s"The RPC stream ${problem}", HttpErrorCode.InvalidResponse))

  /** Check a complete header, and return a frame only if it is invalid */
  private def readHeader(): Option[RPCFrame] =
    val kind = header(0)
    payloadLength =
      ((header(1) & 0xff) << 24) |
        ((header(2) & 0xff) << 16) |
        ((header(3) & 0xff) << 8) |
        (header(4) & 0xff)
    if kind < ValueKind || kind > EndKind || (kind == EndKind && payloadLength != 0) then
      Some(invalid("has a malformed frame"))
    else if payloadLength < 0 || payloadLength > maxPayloadBytes then
      Some(
        invalid(
          s"has a value of ${payloadLength & 0xffffffffL} bytes, over the limit of " +
            s"${maxPayloadBytes} bytes. Raise it with HttpClientConfig.withMaxStreamValueBytes"
        )
      )
    else
      None

  private def append(chunk: Array[Byte], offset: Int, size: Int): Unit =
    val required = payloadSize + size
    if required > payload.length then
      // Exact when the rest is here; doubled otherwise, but never past the declared length
      val capacity = math.min(payloadLength.toLong, math.max(required.toLong, payload.length * 2L))
      payload = java.util.Arrays.copyOf(payload, capacity.toInt)
    System.arraycopy(chunk, offset, payload, payloadSize, size)
    payloadSize = required

  /** Take the complete payload, and get ready for the next header */
  private def readPayload(): RPCFrame =
    // A payload that is read completely fills its array: capacity stops at the declared length
    val bytes =
      if payload.length == payloadLength then
        payload
      else
        java.util.Arrays.copyOf(payload, payloadLength)
    payload = Array.emptyByteArray
    payloadSize = 0
    headerSize = 0
    header(0) match
      case ValueKind =>
        Value(bytes)
      case ErrorKind =>
        ended = true
        Error(bytes)
      case _ =>
        ended = true
        End

end RPCFrameDecoder
