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
package wvlet.uni.http

import wvlet.uni.log.LogSupport
import wvlet.uni.rx.{OnCompletion, OnFailure, OnNext, Rx, RxRunner, RxValve}

import scala.concurrent.{ExecutionContext, Promise}
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*

/**
  * Node.js-based HTTP server implementation, backed by the built-in `http` module. It implements
  * the platform-neutral [[HttpServer]] contract and runs the same [[RxHttpHandler]] /
  * [[RxHttpFilter]] chain as the JVM (Netty) backend.
  *
  * Node's socket bind is asynchronous, so [[localPort]] is only known after the underlying
  * `listening` event fires. Use [[whenReady]] (or `NodeServerConfig.startAndAwait`) before reading
  * the port or connecting a client.
  */
class NodeHttpServer(config: NodeServerConfig) extends HttpServer with LogSupport:

  private given ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.queue

  private val handler: RxHttpHandler = config.effectiveHandler

  private var server: js.Dynamic = null
  // Set synchronously in start() so a second start() before the async bind completes is rejected.
  private var started: Boolean = false
  // Set on the async `listening` event; cleared on stop().
  private var running: Boolean = false
  // Guards stop() so it is idempotent (avoids a double `server.close()`).
  private var stopped: Boolean = false

  private val readyPromise = Promise[NodeHttpServer]()

  // Node binds asynchronously, so readiness is signaled on the `listening` event (see start()).
  override def whenReady: Rx[NodeHttpServer] = Rx.future(readyPromise.future)

  def start(): Unit =
    if started then
      throw IllegalStateException("Server is already started")
    started = true

    val http = NodeModules.builtin("http")
    server =
      http.applyDynamic("createServer")(
        NodeHttpServer.serverOptions(config),
        ((req: js.Dynamic, res: js.Dynamic) => handleRequest(req, res)): js.Function2[
          js.Dynamic,
          js.Dynamic,
          Unit
        ]
      )

    // A bind failure (EADDRINUSE/EACCES) emits `error`, not `listening`. Without this handler the
    // error is uncaught (process crash) and readyPromise never completes, hanging startAndAwait.
    val onError: js.Function1[js.Dynamic, Unit] =
      (err: js.Dynamic) =>
        val message =
          if js.isUndefined(err) || err == null then
            "unknown error"
          else
            s"${err}"
        warn(s"Node server error: ${message}")
        if !readyPromise.isCompleted then
          readyPromise.failure(RuntimeException(s"Node server failed to start: ${message}"))

    val onListening: js.Function0[Unit] =
      () =>
        running = true
        debug(s"Node server started at ${localAddress}")
        readyPromise.success(this)

    server.applyDynamic("on")("error", onError)

    // Node's http server has no built-in WebSocket; handle the raw `upgrade` event ourselves.
    val webSocketRoutes = config.effectiveWebSocketRoutes
    if webSocketRoutes.nonEmpty then
      val onUpgrade: js.Function3[js.Dynamic, js.Dynamic, js.Dynamic, Unit] =
        (req: js.Dynamic, socket: js.Dynamic, head: js.Dynamic) =>
          NodeWebSocket.handleUpgrade(
            req,
            socket,
            head,
            webSocketRoutes,
            config.webSocketMaxFrameSize,
            config.webSocketPingIntervalMillis,
            config.allowedOrigins,
            allowedHosts,
            config.detailedErrors
          )
      server.applyDynamic("on")("upgrade", onUpgrade)

    server.applyDynamic("listen")(config.port, config.host, onListening)

  end start

  private val allowedHosts = config.effectiveAllowedHosts

  // A predicate that throws streams nothing, as on the other backends
  private def isStreamed(head: Request): Boolean = config
    .streamingRequests
    .exists { isStreaming =>
      try
        isStreaming(head)
      catch
        case scala.util.control.NonFatal(_) =>
          false
    }

  private def handleRequest(req: js.Dynamic, res: js.Dynamic): Unit =
    // The whole synchronous setup runs in the createServer callback, outside any later async
    // try/catch, so guard it: an error here (an unknown verb, a null/missing field, ...) must
    // produce a response, not an uncaught exception that crashes the Node process.
    try
      // Node accepts arbitrary verbs; an unknown method is a client error, not a server crash.
      val method =
        HttpMethod.of(req.method.asInstanceOf[String]) match
          case Some(m) =>
            m
          case None =>
            writeResponse(res, Response.badRequest(s"Unsupported HTTP method: ${req.method}"))
            return

      val uri = Request.decodeRequestTarget(req.url.asInstanceOf[String])

      // rawHeaders is a flat [k, v, k, v, ...] array, preserving duplicate header names. Guard
      // against a non-standard/mock request object that lacks it.
      val headersBuilder = HttpMultiMap.newBuilder
      val rawHeaders     =
        if js.isUndefined(req.rawHeaders) || req.rawHeaders == null then
          js.Array[String]()
        else
          req.rawHeaders.asInstanceOf[js.Array[String]]
      var i = 0
      while i + 1 < rawHeaders.length do
        headersBuilder.add(rawHeaders(i), rawHeaders(i + 1))
        i += 2
      val headers = headersBuilder.result()

      HttpServerSecurity.checkHost(headers.get(HttpHeader.Host), allowedHosts) match
        case Some(rejection) =>
          debug(s"Rejected request for host ${headers.get(HttpHeader.Host)}")
          writeResponse(res, rejection)
          return
        case None =>

      val maxContentLength = config.maxContentLength
      val declaredLength   = headers.get(HttpHeader.ContentLength).flatMap(_.trim.toLongOption)
      if declaredLength.exists(_ > maxContentLength) then
        rejectTooLarge(req, res)
        return

      // Count bytes as they arrive: a chunked body declares no length up front
      val bodyChunks = Array.newBuilder[Byte]
      var bodySize   = 0L
      var tooLarge   = false

      def handleBody(): Unit =
        try
          val bytes   = bodyChunks.result()
          val content =
            if bytes.nonEmpty && isStreamed(Request(method = method, uri = uri, headers = headers))
            then
              // Node has buffered the body; hand it over as the stream the handler expects
              HttpContent.stream(
                java.io.ByteArrayInputStream(bytes),
                bytes.length.toLong,
                Some(HttpContent.contentTypeOf(headers))
              )
            else
              HttpContent.fromBytes(bytes, headers)
          val request = Request(method = method, uri = uri, headers = headers, content = content)
          runResponse(res, handler.handle(request))
        catch
          case e: Throwable =>
            if HttpServerSecurity.isClientError(e) then
              debug(s"Error handling request: ${e.getMessage}", e)
            else
              warn(s"Error handling request: ${e.getMessage}", e)
            writeResponse(res, errorResponse(e))

      val onData: js.Function1[js.Dynamic, Unit] =
        (chunk: js.Dynamic) =>
          if !tooLarge then
            val bytes = NodeBytes.toBytes(chunk)
            bodySize += bytes.length
            if bodySize > maxContentLength then
              tooLarge = true
              bodyChunks.clear()
              rejectTooLarge(req, res)
            else
              bodyChunks ++= bytes
          ()

      val onEnd: js.Function0[Unit] =
        () =>
          if !tooLarge then
            handleBody()

      req.applyDynamic("on")("data", onData)
      req.applyDynamic("on")("end", onEnd)
    catch
      case e: Throwable =>
        if HttpServerSecurity.isClientError(e) then
          debug(s"Error initializing request: ${e.getMessage}", e)
        else
          warn(s"Error initializing request: ${e.getMessage}", e)
        writeResponse(res, errorResponse(e))

  end handleRequest

  private def errorResponse(e: Throwable): Response = HttpServerSecurity.errorResponse(
    e,
    config.detailedErrors
  )

  /**
    * Answer 413 and close the connection: the rest of the oversized body is never read, so the
    * connection cannot be reused for another request.
    */
  private def rejectTooLarge(req: js.Dynamic, res: js.Dynamic): Unit =
    debug(s"Rejecting request body larger than ${config.maxContentLength} bytes")
    try
      res.applyDynamic("setHeader")(HttpHeader.Connection, "close")
    catch
      case _: Throwable =>
        ()
    writeResponse(res, Response(HttpStatus.PayloadTooLarge_413))
    try
      // Stop buffering; destroy the socket once the 413 has been flushed
      req.applyDynamic("pause")()
      res.applyDynamic("on")("finish", (() => req.applyDynamic("destroy")()): js.Function0[Unit])
    catch
      case _: Throwable =>
        ()

  private def runResponse(res: js.Dynamic, rx: Rx[Response]): Unit =
    RxRunner.runOnce(rx) {
      case OnNext(response) =>
        writeResponse(res, response.asInstanceOf[Response])
      case OnFailure(e) =>
        if HttpServerSecurity.isClientError(e) then
          debug(s"Error in Rx handler: ${e.getMessage}", e)
        else
          warn(s"Error in Rx handler: ${e.getMessage}", e)
        writeResponse(res, errorResponse(e))
      case OnCompletion =>
        writeResponse(res, Response.notFound)
    }

  private def writeResponse(res: js.Dynamic, unchecked: Response): Unit =
    // Reject CR/LF in headers before anything is written (response splitting)
    val response =
      try
        HttpServerSecurity.validateHeaders(unchecked.headers)
        unchecked
      catch
        case e: IllegalArgumentException =>
          warn(s"Invalid response: ${e.getMessage}", e)
          errorResponse(e)
    // setHeader/end can throw if the client already disconnected (destroyed socket, headers
    // already sent). For async handlers this runs on the event loop outside any caller's try, so
    // an uncaught throw would crash the Node process — guard the whole write here. Every caller
    // (runResponse, handleRequest's catch blocks, the 400 path) relies on this not throwing.
    try
      if response.isStreamed then
        writeStreamedResponse(res, response)
      else
        response.content match
          case file: HttpContent.FileContent =>
            writeFileResponse(res, response, file)
          case _ =>
            writeBufferedResponse(res, response)
    catch
      case e: Throwable =>
        warn(s"Failed to write response: ${e.getMessage}", e)

  end writeResponse

  private def writeBufferedResponse(res: js.Dynamic, response: Response): Unit =
    setHeaders(res, response.headers)
    response
      .content
      .contentType
      .foreach { ct =>
        res.applyDynamic("setHeader")(HttpHeader.ContentType, ct.value)
      }
    res.updateDynamic("statusCode")(response.status.code)
    val bytes = response.content.toContentBytes
    if bytes.isEmpty then
      res.applyDynamic("end")()
    else
      // Node sets Content-Length automatically for a buffered body. The body must be a
      // Uint8Array/Buffer (Node rejects Int8Array), so view the bytes as unsigned.
      res.applyDynamic("end")(NodeBytes.toUint8Array(bytes))

  /**
    * Stream a file body with `fs.createReadStream`, which reads in bounded chunks and pauses while
    * the socket is backed up. A file that ends early leaves the response short of its
    * Content-Length, so the response is destroyed instead of ended.
    */
  private def writeFileResponse(
      res: js.Dynamic,
      response: Response,
      file: HttpContent.FileContent
  ): Unit =
    val fs = NodeModules.builtin("fs")
    // Open synchronously before writing headers, so a file that can't be read gets an error response
    val fd =
      try
        fs.openSync(file.path.posixPath, "r")
      catch
        case e: Throwable =>
          warn(s"Failed to open ${file.path}: ${e.getMessage}")
          writeBufferedResponse(res, errorResponse(e))
          return
    try
      setHeaders(res, response.headers)
      file
        .contentType
        .foreach { ct =>
          res.applyDynamic("setHeader")(HttpHeader.ContentType, ct.value)
        }
      res.applyDynamic("setHeader")(HttpHeader.ContentLength, file.length.toString)
      res.updateDynamic("statusCode")(response.status.code)
      if file.isEmpty then
        // createReadStream can't express an empty range (end = start - 1)
        fs.closeSync(fd)
        res.applyDynamic("end")()
      else
        streamFile(
          res,
          file,
          fs.createReadStream(
            null,
            js.Dynamic
              .literal(
                fd = fd,
                start = file.offset.toDouble,
                end = (file.offset + file.length - 1).toDouble,
                autoClose = true
              )
          )
        )
    catch
      case e: Throwable =>
        // Nothing owns the fd until the read stream is created
        fs.closeSync(fd)
        throw e
    end try

  end writeFileResponse

  private def streamFile(res: js.Dynamic, file: HttpContent.FileContent, stream: js.Dynamic): Unit =
    var sent                                    = 0.0
    val onData: js.Function1[js.Dynamic, Unit]  = chunk => sent += chunk.length.asInstanceOf[Double]
    val onError: js.Function1[js.Dynamic, Unit] =
      e =>
        warn(s"Failed to read ${file.path}: ${e.message}")
        res.applyDynamic("destroy")()
    val onEnd: js.Function0[Unit] =
      () =>
        if sent < file.length.toDouble then
          // The file shrank after its size was taken: the body can't meet its Content-Length
          warn(s"${file.path} ended after ${sent} of ${file.length} bytes")
          res.applyDynamic("destroy")()
        else
          res.applyDynamic("end")()
    // A client that disconnects stops the read, which closes the file
    val onClose: js.Function0[Unit] = () => stream.applyDynamic("destroy")()
    stream.applyDynamic("on")("data", onData)
    stream.applyDynamic("on")("error", onError)
    stream.applyDynamic("on")("end", onEnd)
    res.applyDynamic("on")("close", onClose)
    // end = false: the response is ended in onEnd, once the whole body was read
    stream.applyDynamic("pipe")(res, js.Dynamic.literal(end = false))

  private def writeStreamedResponse(res: js.Dynamic, response: Response): Unit =
    // The client may have left while the handler ran. The "close" event is over then, so nothing
    // would end the stream
    if !res.destroyed.asInstanceOf[Boolean] then
      startStream(res, response)

  private def startStream(res: js.Dynamic, response: Response): Unit =
    // Stream Server-Sent Events or byte chunks. Node uses chunked transfer encoding automatically
    // when no Content-Length is set. This mirrors NettyRequestHandler.sendStreamedResponse.
    res.applyDynamic("setHeader")(HttpHeader.ContentType, response.streamedContentType)
    res.applyDynamic("setHeader")(HttpHeader.CacheControl, "no-cache")
    res.applyDynamic("setHeader")(HttpHeader.Connection, "keep-alive")
    response
      .headers
      .entries
      .foreach { case (name, value) =>
        if !name.equalsIgnoreCase(HttpHeader.ContentType) then
          res.applyDynamic("setHeader")(name, value)
      }
    // Node sends no chunks to an HTTP/1.0 client, so closing the connection ends the body
    if res.req.httpVersion.asInstanceOf[String] == "1.0" then
      res.applyDynamic("setHeader")(HttpHeader.Connection, "close")
      // Such as one copied from an upstream response
      res.applyDynamic("removeHeader")(HttpHeader.TransferEncoding)
    res.updateDynamic("statusCode")(response.status.code)

    def endQuietly(): Unit =
      try
        res.applyDynamic("end")()
      catch
        case e: Throwable =>
          debug(s"Stream end failed: ${e.getMessage}")

    // Holds the sources back while the client reads slowly
    val valve                       = RxValve()
    val onDrain: js.Function0[Unit] =
      () =>
        valve.open()
        valve.resume()
    res.applyDynamic("on")("drain", onDrain)

    val subscription =
      RxRunner.runCancelable(response.streamedBody, valve) { subscription =>
        {
          case OnNext(event) =>
            // write can throw ("write after end"/destroyed socket) if the client left mid-stream;
            // on the event loop that would crash the process, so cancel the stream instead.
            try
              val hasRoom =
                res.applyDynamic("write")(NodeBytes.toUint8Array(event.asInstanceOf[Array[Byte]]))
              if !hasRoom.asInstanceOf[Boolean] then
                valve.close()
            catch
              case e: Throwable =>
                warn(s"Stream write failed, cancelling stream: ${e.getMessage}", e)
                subscription.cancel
          case OnFailure(e) =>
            warn(s"Response stream error: ${e.getMessage}", e)
            // Another source of the stream may still be paused
            subscription.cancel
            if response.isByteStream then
              // Cut the body, so the client can tell that it is not complete
              res.applyDynamic("destroy")()
            else
              endQuietly()
          case OnCompletion =>
            endQuietly()
        }
      }

    // If the client disconnects before the stream finishes, cancel the subscription so the
    // publisher stops running and we don't write to a closed response.
    val onClose: js.Function0[Unit] = () => subscription.cancel
    res.applyDynamic("on")("close", onClose)

  end startStream

  /**
    * Set response headers, preserving duplicate header names (e.g. multiple `Set-Cookie`) by
    * passing an array value to Node when a name appears more than once.
    */
  private def setHeaders(res: js.Dynamic, headers: HttpMultiMap): Unit = headers
    .entries
    .groupBy(_._1)
    .foreach { case (name, kvs) =>
      val values = kvs.map(_._2)
      if values.sizeIs == 1 then
        res.applyDynamic("setHeader")(name, values.head)
      else
        res.applyDynamic("setHeader")(name, values.toJSArray)
    }

  override def stop(): Unit =
    // Check `started`, not `running`: stop() may race a pending bind (started but not yet
    // listening), and the server handle must still be closed and any whenReady waiter unblocked.
    if started && !stopped && server != null then
      stopped = true
      try
        server.applyDynamic("close")()
      catch
        case e: Throwable =>
          debug(s"Node server close failed: ${e.getMessage}")
      running = false
      // If stopped before the bind completed, fail readiness so startAndAwait/whenReady don't hang.
      if !readyPromise.isCompleted then
        readyPromise.failure(IllegalStateException("Server stopped before it finished starting"))
      debug(s"Node server stopped")

  override def awaitTermination(): Unit =
    // Node has no blocking await; the event loop keeps the process alive while the server listens.
    ()

  override def isRunning: Boolean = running

  // The bound address object (`{address, port, family}`), or null before start() / before the
  // `listening` event fires (Node's `server.address()` returns null until then).
  private def boundAddress: js.Dynamic =
    if server == null then
      null
    else
      val addr = server.applyDynamic("address")()
      if js.isUndefined(addr) then
        null
      else
        addr

  // Before the server is listening, fall back to the configured port (matching NettyHttpServer,
  // which returns config.port pre-bind) rather than a -1 sentinel, for cross-backend consistency.
  override def localPort: Int =
    val addr = boundAddress
    if addr == null then
      config.port
    else
      addr.port.asInstanceOf[Int]

  // Report the actually-bound host:port (matching Netty), falling back to the configured host:port
  // before the server is listening. Reads boundAddress once rather than via localPort.
  override def localAddress: String =
    val addr = boundAddress
    if addr == null then
      s"${config.host}:${config.port}"
    else
      s"${addr.address.asInstanceOf[String]}:${addr.port.asInstanceOf[Int]}"

end NodeHttpServer

object NodeHttpServer:
  def apply(config: NodeServerConfig): NodeHttpServer = new NodeHttpServer(config)

  // Node's default headersTimeout, which may not exceed requestTimeout
  private final val NodeHeadersTimeoutMillis = 60000

  /** The `http.createServer` options for the limits set on the config. */
  private[http] def serverOptions(config: NodeServerConfig): js.Dynamic =
    val options = js.Dynamic.literal()
    config.maxHeaderSize.foreach(n => options.maxHeaderSize = n)
    config
      .requestReadTimeoutMillis
      .foreach { ms =>
        options.requestTimeout = ms
        // 0 disables both; otherwise headersTimeout may not exceed requestTimeout
        options.headersTimeout = math.min(ms, NodeHeadersTimeoutMillis)
      }
    config.idleTimeoutMillis.foreach(ms => options.keepAliveTimeout = ms)
    options
