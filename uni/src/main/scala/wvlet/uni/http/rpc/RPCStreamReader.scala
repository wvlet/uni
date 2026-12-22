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

import wvlet.uni.http.{
  ContentType,
  ServerSentEvent,
  ServerSentEventParser,
  ServiceException,
  ServiceStatus
}
import wvlet.uni.msgpack.spi.MessagePack
import wvlet.uni.rx.Rx
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets
import scala.util.control.NonFatal

/**
  * What a part of a streaming RPC response holds: its values, and then the failure that ends the
  * stream, if any
  */
private[rpc] case class RPCStreamPart(values: Seq[Any], failure: Option[Throwable] = None):
  def toRx: Rx[Any] =
    val rx = Rx.fromSeq(values)
    failure.fold(rx)(e => rx.concat(Rx.exception(e)))

private[rpc] object RPCStreamPart:
  val empty: RPCStreamPart                = RPCStreamPart(Seq.empty)
  def failed(e: Throwable): RPCStreamPart = RPCStreamPart(Seq.empty, Some(e))

  /** Decode `items` up to the first one that fails */
  def decode[A](items: Seq[A])(f: A => Any): RPCStreamPart =
    val values                     = Seq.newBuilder[Any]
    var failure: Option[Throwable] = None
    val it                         = items.iterator
    while failure.isEmpty && it.hasNext do
      try
        values += f(it.next())
      catch
        case NonFatal(e) =>
          failure = Some(e)
    RPCStreamPart(values.result(), failure)

/** Reads the values of a streaming RPC response from the chunks of its body. */
private[rpc] trait RPCStreamReader:
  /** Read the values completed by `chunk` */
  def feed(chunk: Array[Byte]): RPCStreamPart

  /** What is left at the end of the body, such as the failure of a stream that was cut */
  def finish(): RPCStreamPart

  /** Whether the server has confirmed the end, so what happens to the connection doesn't matter */
  def isEnded: Boolean = false

private[rpc] object RPCStreamReader:
  /** The reader of the format that the server answered with */
  def apply(
      contentType: Option[ContentType],
      weaver: Weaver[Any],
      method: String,
      maxValueBytes: Int
  ): RPCStreamReader =
    contentType.map(_.fullType) match
      case Some(t) if t == ContentType.ApplicationRPCStream.value =>
        FrameReader(weaver, maxValueBytes)
      case Some(t) if t == ContentType.TextEventStream.value =>
        EventReader(weaver)
      case _ =>
        NotStreamed(method)

  private class FrameReader(weaver: Weaver[Any], maxValueBytes: Int) extends RPCStreamReader:
    private val decoder = RPCFrameDecoder(maxValueBytes)

    override def feed(chunk: Array[Byte]): RPCStreamPart =
      RPCStreamPart.decode(decoder.feed(chunk).filter(_ != RPCFrame.End)) {
        case RPCFrame.Value(msgpack) =>
          MessagePack.checkNestingDepth(msgpack)
          weaver.unweave(msgpack)
        case RPCFrame.Error(json) =>
          throw ServiceException.fromJson(String(json, StandardCharsets.UTF_8))
        case RPCFrame.Invalid(e) =>
          throw e
        case RPCFrame.End =>
          ()
      }

    override def finish(): RPCStreamPart =
      decoder.finish().fold(RPCStreamPart.empty)(RPCStreamPart.failed)

    override def isEnded: Boolean = decoder.isEnded

  end FrameReader

  private class EventReader(weaver: Weaver[Any]) extends RPCStreamReader:
    private val parser = ServerSentEventParser()

    override def feed(chunk: Array[Byte]): RPCStreamPart =
      try
        decode(parser.feed(chunk))
      catch
        case NonFatal(e) =>
          RPCStreamPart.failed(e)

    override def finish(): RPCStreamPart = decode(parser.flush().toSeq)

    private def decode(events: Seq[ServerSentEvent]): RPCStreamPart =
      RPCStreamPart.decode(events) { event =>
        if event.event.contains(RPCDispatcher.ErrorEvent) then
          throw ServiceException.fromJson(event.data)
        else
          weaver.fromJson(event.data)
      }

  /** A server without streaming RPC answers with plain JSON. Fail rather than emit nothing. */
  private class NotStreamed(method: String) extends RPCStreamReader:
    override def feed(chunk: Array[Byte]): RPCStreamPart = finish()
    override def finish(): RPCStreamPart                 = RPCStreamPart.failed(
      ServiceStatus
        .UNIMPLEMENTED_U8
        .newException(
          s"${method} answered without streaming. Does the server support streaming RPC?"
        )
    )

end RPCStreamReader
