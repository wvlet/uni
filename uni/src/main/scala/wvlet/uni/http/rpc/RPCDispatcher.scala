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

import wvlet.uni.http.{ServiceException, ServiceStatus}
import wvlet.uni.http.ContentType
import wvlet.uni.http.HttpAccessLogFilter
import wvlet.uni.http.HttpContent
import wvlet.uni.http.HttpHeader
import wvlet.uni.http.HttpMethod
import wvlet.uni.http.HttpMultiMap
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.http.ServerSentEvent
import wvlet.uni.http.TelemetryFilter
import wvlet.uni.log.LogSupport
import wvlet.uni.rx.Rx
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets
import scala.util.{Failure, Success}

/**
  * Transport-neutral dispatcher for RPC requests.
  *
  * Given one or more [[RPCRouter]]s, this resolves an incoming [[Request]] to a route (`POST
  * /{serviceName}/{methodName}`), decodes the JSON envelope, invokes the method (awaiting `Rx[T]`
  * results), and produces a [[Response]]. The wire format is identical to what the [[RPCClient]]
  * expects, so any transport that can deliver a `Request` and return a `Response` works: HTTP
  * ([[RPCHandler]]), Electron IPC (`wvlet.uni.electron.ElectronRPCServer`), etc.
  *
  * A request that accepts `text/event-stream` first (sent by [[RPCAsyncClient.stream]]) gets every
  * value of the method's `Rx`, instead of only the first one:
  *
  *   - If it also accepts `application/x-uni-rpc-stream`, as Uni's clients do, the response is a
  *     [[wvlet.uni.http.Response.byteStream]] of binary frames: one per value in MessagePack, then
  *     an error or end frame.
  *   - Otherwise each value is a Server-Sent Event whose data is the value's JSON. A failure after
  *     the stream started is sent as an [[RPCDispatcher.ErrorEvent]] event whose data is the RPC
  *     error message JSON, and ends the stream.
  *
  * Failures before the method returns are sent as ordinary error responses.
  *
  * @param routers
  *   service routers to dispatch across. Paths are unique per service, so multiple services can be
  *   served through a single dispatcher.
  * @param detailedErrors
  *   include stack traces of [[ServiceException]]s, and the messages and stack traces of unexpected
  *   exceptions, in error responses. Off by default because such details leak internals; they are
  *   always logged on the server.
  */
class RPCDispatcher(routers: Seq[RPCRouter], detailedErrors: Boolean = false) extends LogSupport:

  /**
    * Include stack traces, and the messages of unexpected exceptions, in error responses (for
    * development only).
    */
  def withDetailedErrors(enabled: Boolean): RPCDispatcher = new RPCDispatcher(routers, enabled)

  // Pre-build a path -> (instance, route) lookup for O(1) dispatch across all routers.
  private val routeMap: Map[String, (Any, RPCRoute)] =
    routers.flatMap(router => router.routes.map(r => r.path -> (router.instance, r))).toMap

  /**
    * Resolve and invoke the RPC method for the given request. Always completes with a [[Response]];
    * RPC failures are encoded as error responses (matching the over-HTTP behavior) rather than
    * failing the returned `Rx`.
    */
  def dispatch(request: Request): Rx[Response] =
    // Only POST is allowed for RPC
    if request.method != HttpMethod.POST then
      Rx.single(
        ServiceStatus
          .INVALID_REQUEST_U1
          .newException(s"RPC requires POST method, got: ${request.method}")
          .toResponse(detailedErrors)
      )
    else
      routeMap.get(request.path) match
        case Some((instance, route)) =>
          handle(instance, route, request)
        case None =>
          debug(s"RPC method not found: ${request.path}")
          Rx.single(
            ServiceStatus
              .NOT_FOUND_U5
              .newException(s"RPC method not found: ${request.path}")
              .toResponse(detailedErrors)
          )

  private def handle(instance: Any, route: RPCRoute, request: Request): Rx[Response] =
    def record(args: Seq[Any]): Unit = HttpAccessLogFilter.recordRPCCall(
      request,
      route.serviceName,
      instance.getClass.getName,
      route.codec.method,
      args
    )
    try
      TelemetryFilter.recordRPC(request, route.serviceName, route.methodName)
      record(Seq.empty)
      // Decode parameters from the request body
      val json = request.content.asString.getOrElse("")
      val args = route.codec.decodeParams(json, Some(instance), request.attributes)
      record(args)

      // Invoke the method
      val result = route.codec.method.call(instance, args*)

      // Handle result - may be Rx for async methods
      val eventStream = RPCDispatcher.acceptsEventStream(request)
      result match
        case rx: Rx[?] if eventStream =>
          Rx.single(streamResponse(rx, route, request))
        case value if eventStream =>
          Rx.single(streamResponse(Rx.single(value), route, request))
        case rx: Rx[?] =>
          rx.map(v => successResponse(v, route))
            .recover {
              case e: ServiceException =>
                e.toResponse(detailedErrors)
              case e =>
                warn(s"Unexpected error in RPC handler: ${e.getMessage}", e)
                errorResponse(e)
            }
        case value =>
          Rx.single(successResponse(value, route))
    catch
      case e: ServiceException =>
        debug(s"RPC error: ${e.status} - ${e.message}")
        Rx.single(e.toResponse(detailedErrors))
      case e: Exception =>
        warn(s"Unexpected error in RPC handler: ${e.getMessage}", e)
        Rx.single(errorResponse(e))
    end try

  end handle

  private def successResponse(value: Any, route: RPCRoute): Response =
    // JSON bytes straight from the codec: no String to build and then encode again
    val json = route.codec.encodeResultBytes(value)
    Response(
      HttpStatus.Ok_200,
      RPCDispatcher.SuccessHeaders,
      HttpContent.ByteContent(json, RPCDispatcher.JsonContentType)
    )

  private def streamResponse(rx: Rx[?], route: RPCRoute, request: Request): Response =
    val response =
      if RPCDispatcher.acceptsBinaryStream(request) then
        binaryStream(rx, route)
      else
        eventStream(rx, route)
    response.addHeader(HttpHeader.XRPCStatus, ServiceStatus.SUCCESS_S0.code.toString)

  private def binaryStream(rx: Rx[?], route: RPCRoute): Response =
    val weaver                  = route.codec.returnWeaver.asInstanceOf[Weaver[Any]]
    val frames: Rx[Array[Byte]] = rx
      .map(v => RPCFrame.encodeValue(weaver, v))
      .concat(Rx.single(RPCFrame.encodeEnd))
      .transform {
        case Success(frame) =>
          frame
        case Failure(e) =>
          RPCFrame.encodeError(errorMessageJson(e).getBytes(StandardCharsets.UTF_8))
      }
      // An operator that throws doesn't end its source, but the error is the last frame
      .takeThrough(RPCFrame.isError)
    Response.byteStream(frames, ContentType.ApplicationRPCStream)

  private def eventStream(rx: Rx[?], route: RPCRoute): Response =
    val events: Rx[ServerSentEvent] = rx
      .map(v => ServerSentEvent.data(route.codec.encodeResult(v)))
      .transform {
        case Success(event) =>
          event
        case Failure(e) =>
          ServerSentEvent.data(errorMessageJson(e)).withEvent(RPCDispatcher.ErrorEvent)
      }
      .takeThrough(_.event.contains(RPCDispatcher.ErrorEvent))
    Response.eventStream(events)

  /** The JSON body [[errorResponse]] would send for `e`, for the error of a stream. */
  private def errorMessageJson(e: Throwable): String =
    if !e.isInstanceOf[ServiceException] then
      warn(s"Unexpected error in RPC stream: ${e.getMessage}", e)
    errorResponse(e).contentAsString.getOrElse("")

  private def errorResponse(e: Throwable): Response =
    e match
      case rpc: ServiceException =>
        rpc.toResponse(detailedErrors)
      case _ =>
        if detailedErrors then
          val wrapped = ServiceStatus
            .INTERNAL_ERROR_I0
            .newException(String.valueOf(e.getMessage), e)
          // Report where the handler failed, not where it was wrapped, as the cause is not sent
          wrapped.setStackTrace(e.getStackTrace)
          wrapped.toResponse(detailedErrors)
        else
          // Hide the stack trace as well as the message, as both can leak internals
          ServiceStatus.INTERNAL_ERROR_I0.newException("Internal error", e).noStackTrace.toResponse

end RPCDispatcher

object RPCDispatcher:
  /**
    * Create a dispatcher serving the given routers.
    */
  def apply(routers: RPCRouter*): RPCDispatcher = new RPCDispatcher(routers.toSeq)

  // Every success response carries the same header and content type; maps are immutable, so they
  // are built once
  private val SuccessHeaders: HttpMultiMap = HttpMultiMap
    .empty
    .add(HttpHeader.XRPCStatus, ServiceStatus.SUCCESS_S0.code.toString)

  private val JsonContentType: Option[ContentType] = Some(ContentType.ApplicationJson)

  /** The SSE event type of a failure in a streaming RPC response. */
  val ErrorEvent: String = "rpc-error"

  /**
    * Whether the caller asked for a streaming response: `text/event-stream` is the first media type
    * it accepts. A client that lists it after another type (`application/json, text/event-stream`)
    * keeps getting the unary JSON answer, as before streaming RPC existed.
    */
  def acceptsEventStream(request: Request): Boolean = request
    .header(HttpHeader.Accept)
    .exists { accept =>
      isMediaType(before(accept, ','), ContentType.TextEventStream)
    }

  /**
    * Whether the caller reads a streaming response in binary frames: it asks for a stream as
    * [[acceptsEventStream]] defines, and lists `application/x-uni-rpc-stream` after
    * `text/event-stream`. That order makes a server without binary frames answer with SSE.
    */
  def acceptsBinaryStream(request: Request): Boolean =
    acceptsEventStream(request) &&
      request
        .header(HttpHeader.Accept)
        .exists { accept =>
          var from  = accept.indexOf(',')
          var found = false
          while !found && from >= 0 do
            val rest = accept.substring(from + 1)
            found = isMediaType(before(rest, ','), ContentType.ApplicationRPCStream)
            from = accept.indexOf(',', from + 1)
          found
        }

  private def isMediaType(accepted: String, contentType: ContentType): Boolean = before(
    accepted,
    ';'
  ).trim.equalsIgnoreCase(contentType.value)

  // indexOf, not split(','): Scala's split(Char) escapes the separator, and on Scala Native an
  // escaped separator compiles a regex on every call
  private def before(s: String, sep: Char): String =
    s.indexOf(sep) match
      case -1 =>
        s
      case i =>
        s.substring(0, i)

end RPCDispatcher
