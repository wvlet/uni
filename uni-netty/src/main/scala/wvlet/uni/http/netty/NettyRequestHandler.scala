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
package wvlet.uni.http.netty

import io.netty.buffer.Unpooled
import io.netty.channel.{
  ChannelFuture,
  ChannelFutureListener,
  ChannelHandlerContext,
  SimpleChannelInboundHandler
}
import io.netty.handler.codec.http.{
  DefaultFullHttpResponse,
  DefaultHttpContent,
  DefaultHttpResponse,
  FullHttpRequest,
  HttpChunkedInput,
  HttpHeaderNames,
  HttpHeaderValues,
  HttpRequest as NettyHttpRequest,
  HttpResponseStatus,
  HttpUtil,
  HttpVersion,
  LastHttpContent
}
import io.netty.handler.codec.http.websocketx.{
  WebSocketFrameAggregator,
  WebSocketServerHandshaker,
  WebSocketServerHandshakerFactory
}
import io.netty.handler.stream.ChunkedFile
import io.netty.handler.timeout.IdleStateHandler
import io.netty.util.concurrent.EventExecutorGroup
import wvlet.uni.http.{
  ConnectionLimiter,
  HttpContent,
  HttpHeader,
  HttpMethod,
  HttpMultiMap,
  HttpServerSecurity,
  HttpStatus,
  Request,
  RequestAttribute,
  Response,
  RxHttpHandler,
  WebSocketRejection,
  WebSocketRoute
}
import wvlet.uni.log.LogSupport
import wvlet.uni.rx.{OnCompletion, OnFailure, OnError, OnNext, Rx, RxRunner}

import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.util.concurrent.{ExecutorService, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.annotation.nowarn
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
  * Netty channel handler that processes HTTP requests using RxHttpHandler
  *
  * @param sseExecutor
  *   shared, bounded thread pool for SSE stream consumption, managed by NettyHttpServer
  * @param streamLimiter
  *   caps the number of open SSE streams; a stream over the limit gets 503
  * @param allowedHosts
  *   accepted `Host` header names; see [[HttpServerSecurity.checkHost]]
  */
class NettyRequestHandler(
    handler: RxHttpHandler,
    sseExecutor: ExecutorService,
    streamLimiter: ConnectionLimiter,
    webSocketRoutes: Seq[WebSocketRoute],
    webSocketMaxFrameSize: Int,
    webSocketPingIntervalMillis: Int,
    wsHandlerExecutor: Option[EventExecutorGroup],
    allowedOrigins: Seq[String],
    allowedHosts: Seq[String],
    detailedErrors: Boolean,
    streamingRequests: Option[Request => Boolean]
) extends SimpleChannelInboundHandler[FullHttpRequest]
    with LogSupport:

  override def channelReadComplete(ctx: ChannelHandlerContext): Unit = ctx.flush()

  override def channelRead0(ctx: ChannelHandlerContext, nettyRequest: FullHttpRequest): Unit =
    val keepAlive = HttpUtil.isKeepAlive(nettyRequest)
    // Methods are case-sensitive (RFC 9110): `get` is not GET, as in the built-in socket server
    val methodName = nettyRequest.method().name()
    if !HttpMethod.of(methodName).exists(_.name == methodName) then
      sendResponse(ctx, Response.notImplemented, keepAlive)
      return
    try
      val request = toUniRequest(ctx, nettyRequest)
      HttpServerSecurity.checkHost(request, allowedHosts) match
        case Some(rejection) =>
          debug(s"Rejected request for host ${request.header(HttpHeader.Host)}")
          sendResponse(ctx, rejection, keepAlive)
        case None =>
          webSocketRouteFor(request, nettyRequest) match
            case Some(route) =>
              handleWebSocketUpgrade(ctx, nettyRequest, request, route)
            case None =>
              val response = handler.handle(request)
              // An HTTP/1.0 client can't read chunks
              val chunked = nettyRequest.protocolVersion().isKeepAliveDefault
              runRxResponse(ctx, response, keepAlive, chunked)
    catch
      case e: Exception =>
        if HttpServerSecurity.isClientError(e) then
          debug(s"Error handling request: ${e.getMessage}", e)
        else
          warn(s"Error handling request: ${e.getMessage}", e)
        sendResponse(ctx, errorResponse(e), keepAlive)

  private def errorResponse(e: Throwable): Response = HttpServerSecurity.errorResponse(
    e,
    detailedErrors
  )

  private def webSocketRouteFor(
      request: Request,
      nettyRequest: FullHttpRequest
  ): Option[WebSocketRoute] =
    if webSocketRoutes.isEmpty || !NettyRequestHandler.isWebSocketUpgrade(nettyRequest) then
      None
    else
      webSocketRoutes.find(_.path == request.path)

  /**
    * Gate the WebSocket upgrade through the route's filter (mirroring airframe — server-wide
    * `filters` apply to the request/response handler path, not the upgrade; pass auth as the route
    * filter). A 2xx result allows the handshake; a non-2xx response rejects it; an empty `Rx`
    * closes the connection. The Netty request is retained across the (possibly async) filter and
    * released exactly once on every path.
    */
  private def handleWebSocketUpgrade(
      ctx: ChannelHandlerContext,
      nettyRequest: FullHttpRequest,
      request: Request,
      route: WebSocketRoute
  ): Unit =
    HttpServerSecurity.checkWebSocketOrigin(request, allowedOrigins) match
      case Some(rejection) =>
        debug(s"Rejected WebSocket upgrade from origin ${request.header(HttpHeader.Origin)}")
        sendResponse(ctx, rejection, keepAlive = false)
        return
      case None =>
    // Capture the request as threaded through the filter, so attributes a filter adds during the
    // handshake (e.g. an authenticated principal) reach the WebSocketContext.
    val upgradeRequest = AtomicReference[Request](request)
    val gate           = RxHttpHandler { req =>
      upgradeRequest.set(req)
      Rx.single(Response.ok)
    }
    // Build (apply) the filter before retaining: a synchronous failure here writes a 500 and returns
    // without leaking the retained buffer.
    val filtered: Rx[Response] =
      try
        route.filter.apply(request, gate)
      catch
        case NonFatal(e) =>
          if HttpServerSecurity.isClientError(e) then
            debug(s"WebSocket upgrade filter error: ${e.getMessage}", e)
          else
            warn(s"WebSocket upgrade filter error: ${e.getMessage}", e)
          if route.closeOnRejection then
            // doWebSocketHandshake releases the request it is handed
            nettyRequest.retain()
            doWebSocketHandshake(
              ctx,
              nettyRequest,
              request,
              WebSocketRejection.rejectingRoute(route, errorResponse(e))
            )
          else
            sendResponse(ctx, errorResponse(e), keepAlive = false)
          return

    nettyRequest.retain()
    val handled = AtomicBoolean(false)
    // A readable rejection completes the handshake and closes with 4000 + status; doWebSocketHandshake
    // then owns the retained request.
    def reject(response: Response): Unit =
      if route.closeOnRejection then
        doWebSocketHandshake(
          ctx,
          nettyRequest,
          upgradeRequest.get(),
          WebSocketRejection.rejectingRoute(route, response)
        )
      else
        sendResponse(ctx, response, keepAlive = false)
        nettyRequest.release()

    // Release the retained request exactly once: the success path hands ownership to
    // doWebSocketHandshake (released in its finally / on a rejected event-loop task); every other
    // path — including a synchronous failure inside RxRunner.runOnce — releases here. runOnce (not
    // run) suffices: we only need the filter's first response (or its completion) to decide.
    try
      RxRunner.runOnce(filtered) {
        case OnNext(resp) =>
          if handled.compareAndSet(false, true) then
            val response = resp.asInstanceOf[Response]
            if response.isSuccessful then
              doWebSocketHandshake(ctx, nettyRequest, upgradeRequest.get(), route)
            else
              reject(response)
        case OnFailure(e) =>
          if handled.compareAndSet(false, true) then
            if HttpServerSecurity.isClientError(e) then
              debug(s"WebSocket upgrade error: ${e.getMessage}", e)
            else
              warn(s"WebSocket upgrade error: ${e.getMessage}", e)
            reject(errorResponse(e))
        case OnCompletion =>
          // The filter completed without emitting a response: release and close so the client
          // doesn't hang waiting for a handshake that won't come.
          if handled.compareAndSet(false, true) then
            if route.closeOnRejection then
              reject(Response.forbidden)
            else
              nettyRequest.release()
              ctx.close()
      }
    catch
      case NonFatal(e) =>
        if handled.compareAndSet(false, true) then
          if HttpServerSecurity.isClientError(e) then
            debug(s"WebSocket upgrade failed: ${e.getMessage}", e)
          else
            warn(s"WebSocket upgrade failed: ${e.getMessage}", e)
          sendResponse(ctx, errorResponse(e), keepAlive = false)
          nettyRequest.release()
    end try
  end handleWebSocketUpgrade

  private def doWebSocketHandshake(
      ctx: ChannelHandlerContext,
      nettyRequest: FullHttpRequest,
      request: Request,
      route: WebSocketRoute
  ): Unit =
    // Pipeline mutation must run on the channel event loop.
    val handshakeTask: Runnable =
      () =>
        try
          val location  = NettyRequestHandler.webSocketLocation(ctx, nettyRequest)
          val wsFactory = WebSocketServerHandshakerFactory(
            location,
            null,
            true,
            webSocketMaxFrameSize
          )
          val handshaker: WebSocketServerHandshaker = wsFactory.newHandshaker(nettyRequest)
          if handshaker == null then
            WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(ctx.channel())
          else
            val wsContext   = NettyWebSocketContext(ctx.channel(), request, handshaker)
            val userHandler = route.handlerFactory(request)
            val wsHandler   = NettyWebSocketHandler(
              userHandler,
              wsContext,
              webSocketPingIntervalMillis
            )
            val pipeline = ctx.pipeline()
            // A WebSocket connection is long-lived: stop waiting for the next HTTP request
            if pipeline.get(NettyHttpServer.RequestReadTimeoutHandlerName) != null then
              pipeline.remove(NettyHttpServer.RequestReadTimeoutHandlerName)
            if pipeline.get(NettyHttpServer.RequestArrivalProbeName) != null then
              pipeline.remove(NettyHttpServer.RequestArrivalProbeName)
            val future = handshaker.handshake(ctx.channel(), nettyRequest)
            // Coalesce continuation frames so the handler sees whole messages.
            pipeline.addLast("wsAggregator", WebSocketFrameAggregator(webSocketMaxFrameSize))
            // Reader-idle heartbeat: fire userEventTriggered after pingIntervalMillis of no inbound
            // frame, so the WS handler can ping and reap an unresponsive peer.
            if webSocketPingIntervalMillis > 0 then
              pipeline.addLast(
                "wsIdle",
                IdleStateHandler(webSocketPingIntervalMillis.toLong, 0, 0, TimeUnit.MILLISECONDS)
              )
            wsHandlerExecutor match
              case Some(executor) =>
                // Netty 4.2 deprecates per-handler executors without a drop-in replacement; keep them
                // so blocking handlers stay off the event loop.
                pipeline.addLast(
                  executor,
                  NettyHttpServer.WebSocketHandlerName,
                  wsHandler
                ): @nowarn("cat=deprecation")
              case None =>
                pipeline.addLast(NettyHttpServer.WebSocketHandlerName, wsHandler)
            pipeline.remove(this)
            // onOpen runs on the WS handler's own (serialized) executor, so it precedes any frame.
            // Look the context up by handler instance (type-safe) and null-guard defensively.
            Option(pipeline.context(wsHandler)).foreach { wsCtx =>
              wsCtx.executor().execute(() => wsHandler.notifyOpen())
            }
            future.addListener(
              new ChannelFutureListener:
                override def operationComplete(f: ChannelFuture): Unit =
                  if !f.isSuccess then
                    ctx.close()
            )
          end if
        catch
          case NonFatal(e) =>
            warn(s"Failed to perform WebSocket handshake: ${e.getMessage}", e)
            ctx.close()
        finally
          nettyRequest.release()

    try
      ctx.channel().eventLoop().execute(handshakeTask)
    catch
      case NonFatal(e) =>
        // The event loop rejected the task (e.g. the server is shutting down): release the retained
        // request here (the task's finally will never run) to avoid a buffer leak.
        warn(s"Failed to schedule WebSocket handshake: ${e.getMessage}", e)
        nettyRequest.release()
        ctx.close()
  end doWebSocketHandshake

  private def runRxResponse(
      ctx: ChannelHandlerContext,
      rx: Rx[Response],
      keepAlive: Boolean,
      chunked: Boolean
  ): Unit =
    // runOnce can still report OnCompletion after the first OnNext; answer only the first event so
    // a completed handler never appends a 404 to the response (or to an SSE stream) it already sent
    val responded = AtomicBoolean(false)
    RxRunner.runOnce(rx) {
      case OnNext(response) =>
        if responded.compareAndSet(false, true) then
          val resp = response.asInstanceOf[Response]
          try
            if resp.isStreamed then
              sendStreamedResponse(ctx, resp, chunked)
            else
              sendResponse(ctx, resp, keepAlive)
          catch
            case e: IllegalArgumentException =>
              // e.g. a header value containing CR/LF, rejected before anything was written
              warn(s"Invalid response: ${e.getMessage}", e)
              sendResponse(ctx, errorResponse(e), keepAlive = false)
      case OnFailure(e) =>
        if responded.compareAndSet(false, true) then
          if HttpServerSecurity.isClientError(e) then
            debug(s"Error in Rx handler: ${e.getMessage}", e)
          else
            warn(s"Error in Rx handler: ${e.getMessage}", e)
          sendResponse(ctx, errorResponse(e), keepAlive)
      case OnCompletion =>
        if responded.compareAndSet(false, true) then
          sendResponse(ctx, Response.notFound, keepAlive)
    }

  end runRxResponse

  private def sendStreamedResponse(
      ctx: ChannelHandlerContext,
      response: Response,
      chunked: Boolean
  ): Unit =
    if !streamLimiter.tryAcquire() then
      warn(s"Too many concurrent streams (limit ${streamLimiter.limit}); rejecting with 503")
      sendResponse(ctx, Response.serviceUnavailable, keepAlive = false)
      return
    // The stream ends by closing the connection, so the slot is held until then
    val releaseSlot: ChannelFutureListener = _ => streamLimiter.release()
    ctx.channel().closeFuture().addListener(releaseSlot)

    // Send initial SSE response headers. Without chunks, closing the connection ends the body
    val nettyResponse = DefaultHttpResponse(
      HttpVersion.HTTP_1_1,
      HttpResponseStatus.valueOf(response.status.code)
    )
    nettyResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, response.streamedContentType)
    nettyResponse.headers().set(HttpHeaderNames.CACHE_CONTROL, HttpHeaderValues.NO_CACHE)
    // The channel is closed after the last chunk of the stream, so the connection must not be reused
    nettyResponse.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)

    // Copy custom headers from response (skip Content-Type and Connection as they're already set)
    HttpServerSecurity.validateHeaders(response.headers)
    response
      .headers
      .entries
      .foreach { case (name, value) =>
        if !name.equalsIgnoreCase(HttpHeader.ContentType) &&
          !name.equalsIgnoreCase(HttpHeader.Connection)
        then
          nettyResponse.headers().set(name, value)
      }
    if chunked then
      nettyResponse.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED)
    else
      nettyResponse.headers().remove(HttpHeaderNames.TRANSFER_ENCODING)

    // Remove the content compressor for SSE to prevent buffering/encoding issues
    // with chunked streaming responses written from non-event-loop threads.
    // SSE events should not be compressed as it adds latency.
    try
      ctx.pipeline().remove(NettyHttpServer.CompressorHandler)
    catch
      case _: java.util.NoSuchElementException =>
        ()

    // A byte stream that failed is cut without its last chunk, so the client can tell. The empty
    // buffer lets the chunks before it go out first
    def endFailed(): Unit =
      if ctx.channel().isActive then
        val last =
          if response.isByteStream then
            Unpooled.EMPTY_BUFFER
          else
            LastHttpContent.EMPTY_LAST_CONTENT
        ctx.writeAndFlush(last).addListener(ChannelFutureListener.CLOSE)

    // Offload stream consumption to a separate thread pool to avoid blocking
    // the Netty event loop with long-running streams. The task writes the headers, so a stream the
    // pool rejects can still be answered with 503.
    // ctx.writeAndFlush() is thread-safe in Netty and can be called from any thread.
    try
      sseExecutor.execute { () =>
        try
          ctx.writeAndFlush(nettyResponse)
          val backpressure  = ctx.pipeline().get(classOf[WriteBackpressureHandler])
          def start(): Unit =
            RxRunner.runCancelable(response.streamedBody) { subscription =>
              // A client that disconnects (or aborts its fetch) can't read the rest; stop producing
              // it. The listener runs right away if the channel is already closed.
              ctx
                .channel()
                .closeFuture()
                .addListener((_: io.netty.util.concurrent.Future[?]) => subscription.cancel)

              {
                case OnNext(event) =>
                  // Copied: the source may reuse its array before the write completes
                  val buf = Unpooled.copiedBuffer(event.asInstanceOf[Array[Byte]])
                  ctx.writeAndFlush(DefaultHttpContent(buf))
                  // Hold the source back while the client reads slowly
                  if backpressure != null && RxRunner.isOnDemand then
                    backpressure.awaitWritable()
                case OnFailure(e) =>
                  warn(s"Response stream error: ${e.getMessage}", e)
                  endFailed()
                case OnCompletion =>
                  ctx
                    .writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT)
                    .addListener(ChannelFutureListener.CLOSE)
              }
            }
          // This thread serves only this stream, so it can always wait
          RxRunner.onDemand(start())
        catch
          case e: Exception =>
            warn(s"Response stream processing error: ${e.getMessage}", e)
            endFailed()
      }
    catch
      case _: java.util.concurrent.RejectedExecutionException =>
        // Every pool thread is busy: a stream whose slot was just freed by a closed channel can
        // still have its consumer task running (e.g. a blocking source), or the pool is shutting down
        warn("SSE executor is saturated; rejecting the stream with 503")
        sendResponse(ctx, Response.serviceUnavailable, keepAlive = false)
    end try

  end sendStreamedResponse

  private def sendResponse(
      ctx: ChannelHandlerContext,
      response: Response,
      keepAlive: Boolean
  ): Unit =
    response.content match
      case file: HttpContent.FileContent =>
        sendFileResponse(ctx, response, file, keepAlive)
      case _ =>
        sendBufferedResponse(ctx, response, keepAlive)

  private def sendBufferedResponse(
      ctx: ChannelHandlerContext,
      response: Response,
      keepAlive: Boolean
  ): Unit =
    val nettyResponse = toNettyResponse(response)

    if keepAlive then
      nettyResponse.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE)
      ctx.writeAndFlush(nettyResponse)
    else
      nettyResponse.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
      ctx.writeAndFlush(nettyResponse).addListener(ChannelFutureListener.CLOSE)

  /**
    * Stream a file body in chunks through the pipeline's ChunkedWriteHandler, so the file is never
    * held in memory. A file that ends early fails the write, and the connection is closed, since
    * the response can no longer meet its Content-Length.
    */
  private def sendFileResponse(
      ctx: ChannelHandlerContext,
      response: Response,
      file: HttpContent.FileContent,
      keepAlive: Boolean
  ): Unit =
    HttpServerSecurity.validateHeaders(response.headers)
    // Open before writing anything, so a file that can't be read still gets an error response
    val chunks =
      try
        val raf = RandomAccessFile(file.path.path, "r")
        try
          ChunkedFile(raf, file.offset, file.length, NettyRequestHandler.FileChunkSize)
        catch
          case e: Throwable =>
            raf.close()
            throw e
      catch
        case NonFatal(e) =>
          warn(s"Failed to open ${file.path}: ${e.getMessage}", e)
          sendBufferedResponse(ctx, errorResponse(e), keepAlive)
          return

    val nettyResponse = DefaultHttpResponse(
      HttpVersion.HTTP_1_1,
      HttpResponseStatus.valueOf(response.status.code)
    )
    response
      .headers
      .entries
      .foreach { case (name, value) =>
        nettyResponse.headers().add(name, value)
      }
    file
      .contentType
      .foreach { ct =>
        nettyResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, ct.value)
      }
    nettyResponse.headers().set(HttpHeaderNames.CONTENT_LENGTH, file.length)
    nettyResponse
      .headers()
      .set(
        HttpHeaderNames.CONNECTION,
        if keepAlive then
          HttpHeaderValues.KEEP_ALIVE
        else
          HttpHeaderValues.CLOSE
      )
    ctx.write(nettyResponse)
    // ChunkedWriteHandler closes the file when the write ends, fails, or the channel goes inactive
    ctx
      .writeAndFlush(HttpChunkedInput(chunks))
      .addListener { (f: ChannelFuture) =>
        if !f.isSuccess then
          debug(s"File response for ${file.path} failed: ${f.cause()}")
          f.channel().close()
        else if !keepAlive then
          f.channel().close()
      }

  end sendFileResponse

  private def toUniRequest(ctx: ChannelHandlerContext, nettyRequest: FullHttpRequest): Request =
    val method = HttpMethod
      .of(nettyRequest.method().name())
      .getOrElse {
        throw IllegalArgumentException(s"Unsupported HTTP method: ${nettyRequest.method().name()}")
      }
    val uri = Request.decodeRequestTarget(nettyRequest.uri())

    val headersBuilder = HttpMultiMap.newBuilder
    nettyRequest
      .headers()
      .entries()
      .asScala
      .foreach { entry =>
        headersBuilder.add(entry.getKey, entry.getValue)
      }

    val content =
      val buf = nettyRequest.content()
      if buf.readableBytes() > 0 then
        val bytes = new Array[Byte](buf.readableBytes())
        buf.readBytes(bytes)
        if NettyRequestHandler.isStreamed(
            streamingRequests,
            nettyRequest.method().name(),
            nettyRequest.uri(),
            nettyRequest.headers()
          )
        then
          // Netty has buffered the body already; hand it over as the stream the handler expects
          HttpContent.stream(
            java.io.ByteArrayInputStream(bytes),
            bytes.length.toLong,
            Some(HttpContent.contentTypeOf(headersBuilder.result()))
          )
        else
          HttpContent.fromBytes(bytes, headersBuilder.result())
      else
        HttpContent.Empty

    val request = Request(
      method = method,
      uri = uri,
      headers = headersBuilder.result(),
      content = content
    )
    ctx.channel().remoteAddress() match
      case addr: InetSocketAddress =>
        val host = addr.getHostString
        // Bracket IPv6 hosts so the port stays unambiguous, as in a URI authority
        val authority =
          if host.contains(':') then
            s"[${host}]:${addr.getPort}"
          else
            s"${host}:${addr.getPort}"
        request.withAttribute(RequestAttribute.RemoteAddress, authority)
      case _ =>
        request

  end toUniRequest

  private def toNettyResponse(response: Response): DefaultFullHttpResponse =
    HttpServerSecurity.validateHeaders(response.headers)
    val status = HttpResponseStatus.valueOf(response.status.code)

    val content      = response.content
    val contentBytes = content.toContentBytes
    val buf          = Unpooled.wrappedBuffer(contentBytes)

    val nettyResponse = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, buf)

    response
      .headers
      .entries
      .foreach { case (name, value) =>
        nettyResponse.headers().add(name, value)
      }

    content
      .contentType
      .foreach { ct =>
        nettyResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, ct.value)
      }

    nettyResponse.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentBytes.length)

    nettyResponse

  override def exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable): Unit =
    if NettyRequestHandler.isBenignIOException(cause) then
      debug(s"Benign I/O exception: ${cause.getMessage}")
    else
      warn(s"Channel exception: ${cause.getMessage}", cause)
    ctx.close()

end NettyRequestHandler

object NettyRequestHandler:
  // Bytes read from a file per chunk of a streamed response
  private val FileChunkSize = 64 * 1024

  def apply(
      handler: RxHttpHandler,
      sseExecutor: ExecutorService,
      webSocketRoutes: Seq[WebSocketRoute],
      webSocketMaxFrameSize: Int,
      webSocketPingIntervalMillis: Int,
      wsHandlerExecutor: Option[EventExecutorGroup],
      streamLimiter: ConnectionLimiter = ConnectionLimiter(Int.MaxValue),
      allowedOrigins: Seq[String] = Nil,
      allowedHosts: Seq[String] = Seq("*"),
      detailedErrors: Boolean = false,
      streamingRequests: Option[Request => Boolean] = None
  ): NettyRequestHandler =
    new NettyRequestHandler(
      handler,
      sseExecutor,
      streamLimiter,
      webSocketRoutes,
      webSocketMaxFrameSize,
      webSocketPingIntervalMillis,
      wsHandlerExecutor,
      allowedOrigins,
      allowedHosts,
      detailedErrors,
      streamingRequests
    )

  /**
    * Whether `streamingRequests` accepts the request head, as the socket server decides it before
    * reading the body. A predicate that throws, or a method Uni doesn't know, streams nothing.
    */
  private[netty] def isStreamed(
      streamingRequests: Option[Request => Boolean],
      method: String,
      uri: String,
      headers: io.netty.handler.codec.http.HttpHeaders
  ): Boolean = streamingRequests.exists { isStreaming =>
    HttpMethod
      .of(method)
      .exists { m =>
        val builder = HttpMultiMap.newBuilder
        headers.entries().asScala.foreach(e => builder.add(e.getKey, e.getValue))
        try
          isStreaming(Request(m, Request.decodeRequestTarget(uri), builder.result()))
        catch
          case NonFatal(_) =>
            false
      }
  }

  /**
    * Whether the request is a WebSocket upgrade (`Connection: Upgrade` + `Upgrade: websocket`).
    * Uses `containsValue(..., ignoreCase=true)` so a comma-separated
    * `Connection: keep-alive, Upgrade` still matches per token.
    */
  private[netty] def isWebSocketUpgrade(msg: NettyHttpRequest): Boolean =
    val headers = msg.headers()
    headers.containsValue(HttpHeaderNames.CONNECTION, HttpHeaderValues.UPGRADE, true) &&
    headers.containsValue(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET, true)

  private[netty] def webSocketLocation(ctx: ChannelHandlerContext, req: NettyHttpRequest): String =
    val scheme =
      if ctx.pipeline().get(classOf[io.netty.handler.ssl.SslHandler]) != null then
        "wss"
      else
        "ws"
    val host = Option(req.headers().get(HttpHeaderNames.HOST)).getOrElse("localhost")
    s"${scheme}://${host}${req.uri()}"

  // "Connection reset" also matches "Connection reset by peer" via contains check
  private val benignIOExceptionMessages = Set("Connection reset", "Broken pipe")

  /**
    * Check if the exception is a benign I/O error that commonly occurs during normal operations,
    * such as client disconnections or network interruptions. These exceptions should be logged at
    * DEBUG level. This method traverses the entire exception cause chain.
    */
  def isBenignIOException(cause: Throwable): Boolean =
    @scala.annotation.tailrec
    def loop(ex: Throwable): Boolean =
      if ex == null then
        false
      else
        ex match
          case _: io.netty.handler.codec.PrematureChannelClosureException =>
            true
          // A client that stopped reading a response, closed by the write timeout
          case _: io.netty.handler.timeout.WriteTimeoutException =>
            true
          case _: java.nio.channels.ClosedChannelException =>
            true
          case e: java.io.IOException =>
            val msg = e.getMessage
            if msg != null && benignIOExceptionMessages.exists(m => msg.contains(m)) then
              true
            else
              loop(ex.getCause)
          case _ =>
            loop(ex.getCause)
    loop(cause)

end NettyRequestHandler
