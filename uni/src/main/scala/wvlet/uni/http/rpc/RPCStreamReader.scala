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
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets
import scala.util.{Failure, Success, Try}

/** Reads the values of a streaming RPC response from the chunks of its body. */
private[rpc] trait RPCStreamReader:
  /** The values completed by `chunk`. A failure ends the stream. */
  def feed(chunk: Array[Byte]): Seq[Try[Any]]

  /** What is left at the end of the body, such as the failure of a stream that was cut */
  def finish(): Seq[Try[Any]]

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

    override def feed(chunk: Array[Byte]): Seq[Try[Any]] = decoder
      .feed(chunk)
      .collect {
        case RPCFrame.Value(msgpack) =>
          Try(weaver.unweave(msgpack))
        case RPCFrame.Error(json) =>
          Try(throw ServiceException.fromJson(String(json, StandardCharsets.UTF_8)))
        case RPCFrame.Invalid(e) =>
          Failure(e)
      }

    override def finish(): Seq[Try[Any]] = decoder.finish().map(Failure(_)).toSeq

  private class EventReader(weaver: Weaver[Any]) extends RPCStreamReader:
    private val parser = ServerSentEventParser()

    override def feed(chunk: Array[Byte]): Seq[Try[Any]] =
      Try(parser.feed(chunk)) match
        case Success(events) =>
          events.map(decode)
        case Failure(e) =>
          Seq(Failure(e))

    override def finish(): Seq[Try[Any]] = parser.flush().map(decode).toSeq

    private def decode(event: ServerSentEvent): Try[Any] = Try {
      if event.event.contains(RPCDispatcher.ErrorEvent) then
        throw ServiceException.fromJson(event.data)
      else
        weaver.fromJson(event.data)
    }

  /** A server without streaming RPC answers with plain JSON. Fail rather than emit nothing. */
  private class NotStreamed(method: String) extends RPCStreamReader:
    override def feed(chunk: Array[Byte]): Seq[Try[Any]] = Seq.empty
    override def finish(): Seq[Try[Any]]                 = Seq(
      Failure(
        ServiceStatus
          .UNIMPLEMENTED_U8
          .newException(
            s"${method} answered without streaming. Does the server support streaming RPC?"
          )
      )
    )

end RPCStreamReader
