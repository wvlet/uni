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

import wvlet.uni.http.rpc.{RPCHandler, RPCRouter}
import wvlet.uni.rx.Rx

/**
  * An HTTP server configuration that runs unchanged on every platform: `start()` serves it with the
  * built-in server on the JVM (or Netty, when uni-netty is on the classpath), `NativeServer` on
  * Scala Native, and `NodeServer` on Scala.js. Create one with [[Http.server]].
  *
  * It holds the settings the backends share. Each backend applies the ones it supports, and the
  * setter of each says which backends ignore it. For backend-only options, pass [[ServerOptions]]
  * to [[withBackend]], e.g. from a JVM-only source file or a platform's `Design`:
  * {{{
  * Http.server.withPort(8080).withBackend(Netty.options.withHandlerExecutorThreads(8))
  * }}}
  */
case class HttpServerConfig(
    name: String = "http-server",
    // Loopback by default; use withHost("0.0.0.0") to accept connections from other hosts
    host: String = "127.0.0.1",
    port: Int = 8080,
    handler: RxHttpHandler = RxHttpHandler.notFound,
    filters: Seq[RxHttpFilter] = Seq.empty,
    // WebSocket routes, matched by path during the HTTP upgrade handshake
    override val webSocketRoutes: Seq[WebSocketRoute] = Nil,
    // Browser origins allowed to open WebSocket connections, besides same-origin ("*" allows all)
    override val allowedOrigins: Seq[String] = Nil,
    // Host names accepted in the Host header (DNS rebinding protection). Empty: loopback names for
    // a loopback-bound server, every host otherwise ("*" allows all)
    override val allowedHosts: Seq[String] = Nil,
    // Include exception messages in 500 responses (for development only)
    override val detailedErrors: Boolean = false,
    // Maximum size (bytes) of a request body. None: the backend's default
    maxContentLength: Option[Int] = None,
    // Maximum size (bytes) of an inbound WebSocket message. None: the backend's default
    webSocketMaxFrameSize: Option[Int] = None,
    // Ping/pong heartbeat interval for WebSocket connections (0 disables it). None: the backend's
    // default
    webSocketPingIntervalMillis: Option[Int] = None,
    // The limits and timeouts below take the backend's default when None. Each one's setter says
    // which backends ignore it.
    maxInitialLineLength: Option[Int] = None,
    maxHeaderSize: Option[Int] = None,
    requestReadTimeoutMillis: Option[Int] = None,
    writeTimeoutMillis: Option[Int] = None,
    idleTimeoutMillis: Option[Int] = None,
    requestDecompression: Option[Boolean] = None,
    maxDecompressedRequestSize: Option[Int] = None,
    maxStreamingConnections: Option[Int] = None,
    shutdownTimeoutMillis: Option[Long] = None,
    // Requests whose body the handler reads as a stream, decided on the request head
    override val streamingRequests: Option[Request => Boolean] = None,
    maxStreamingRequestSize: Option[Long] = None,
    streamingRequestTimeoutMillis: Option[Long] = None,
    // Backend-only options; each backend applies the ones of its own type
    backendOptions: Seq[ServerOptions] = Nil
) extends HttpServerConfigBase:

  def withName(name: String): HttpServerConfig = copy(name = name)
  def withHost(host: String): HttpServerConfig = copy(host = host)
  def withPort(port: Int): HttpServerConfig    = copy(port = port)

  def withHandler(handler: HttpHandler): HttpServerConfig = copy(handler =
    RxHttpHandler.fromSync(handler)
  )

  def withHandler(f: Request => Response): HttpServerConfig = copy(handler =
    RxHttpHandler.fromFunction(f)
  )

  def withRxHandler(handler: RxHttpHandler): HttpServerConfig = copy(handler = handler)

  def withRxHandler(f: Request => Rx[Response]): HttpServerConfig = copy(handler = RxHttpHandler(f))

  /**
    * Serve the RPC methods of the router. A shortcut for `withRxHandler(RPCHandler(router))`, so it
    * replaces any handler set before. To configure the handler (e.g. `withDetailedErrors`), create
    * an [[wvlet.uni.http.rpc.RPCHandler]] and pass it to [[withRxHandler]].
    */
  def withRPCHandler(router: RPCRouter): HttpServerConfig = withRxHandler(RPCHandler(router))

  def withFilter(filter: RxHttpFilter): HttpServerConfig = copy(filters = filters :+ filter)

  def withFilters(filters: Seq[RxHttpFilter]): HttpServerConfig = copy(filters =
    this.filters ++ filters
  )

  /** Register a WebSocket route; the factory creates a fresh handler per accepted connection. */
  def withWebSocketRoute(path: String)(
      handlerFactory: Request => WebSocketHandler
  ): HttpServerConfig = withWebSocketRoute(path, RxHttpFilter.identity)(handlerFactory)

  /** Register a WebSocket route with a filter that gates the upgrade handshake (e.g. for auth). */
  def withWebSocketRoute(path: String, filter: RxHttpFilter)(
      handlerFactory: Request => WebSocketHandler
  ): HttpServerConfig = withWebSocketRoute(WebSocketRoute(path, handlerFactory, filter))

  /**
    * Register a configured WebSocket route, e.g. one built with
    * `WebSocketRoute(path, factory, authFilter).withCloseOnRejection()`.
    */
  def withWebSocketRoute(route: WebSocketRoute): HttpServerConfig = copy(webSocketRoutes =
    webSocketRoutes :+ route
  )

  /**
    * Allow WebSocket connections from these browser origins (e.g. `https://app.example.com`) in
    * addition to same-origin pages. Pass `"*"` to allow every origin.
    */
  def withAllowedOrigins(origins: String*): HttpServerConfig = copy(allowedOrigins = origins.toSeq)

  /**
    * Accept only requests whose `Host` header names one of these hosts (port ignored), to prevent
    * DNS rebinding. Entries are exact names or `*.suffix`; `"*"` allows every host.
    */
  def withAllowedHosts(hosts: String*): HttpServerConfig = copy(allowedHosts = hosts.toSeq)

  /** Accept every `Host` header. Exposes a loopback server to DNS rebinding from web pages. */
  def noHostCheck: HttpServerConfig = withAllowedHosts("*")

  def withDetailedErrors(enabled: Boolean): HttpServerConfig = copy(detailedErrors = enabled)
  def noDetailedErrors: HttpServerConfig                     = withDetailedErrors(false)

  /**
    * Limit a request body to this many bytes; larger requests are rejected. On Scala Native the
    * limit covers the request headers too.
    */
  def withMaxContentLength(bytes: Int): HttpServerConfig =
    require(bytes > 0, "maxContentLength must be positive")
    copy(maxContentLength = Some(bytes))

  def withWebSocketMaxFrameSize(sizeInBytes: Int): HttpServerConfig =
    require(sizeInBytes > 0, "webSocketMaxFrameSize must be positive")
    copy(webSocketMaxFrameSize = Some(sizeInBytes))

  def withWebSocketPingIntervalMillis(millis: Int): HttpServerConfig =
    require(millis >= 0, "webSocketPingIntervalMillis must be >= 0")
    copy(webSocketPingIntervalMillis = Some(millis))

  /**
    * Limit the request line (method, target, and version) to this many bytes; longer ones get 414.
    * Default: 4096. Ignored on Node.js, whose `maxHeaderSize` covers the request line too.
    */
  def withMaxInitialLineLength(bytes: Int): HttpServerConfig =
    require(bytes > 0, "maxInitialLineLength must be positive")
    copy(maxInitialLineLength = Some(bytes))

  /**
    * Limit the request headers to this many bytes; larger ones get 431. Default: 8192 (Node.js:
    * 16384, counting the request line too).
    */
  def withMaxHeaderSize(bytes: Int): HttpServerConfig =
    require(bytes > 0, "maxHeaderSize must be positive")
    copy(maxHeaderSize = Some(bytes))

  /**
    * Close a connection that doesn't deliver a whole request within this time once the request
    * starts arriving, to bound clients that trickle bytes (slowloris). On Netty without
    * [[withIdleTimeoutMillis]], the clock starts when the connection opens or the last response
    * ends, so it also closes idle connections. Default: 30 s (Node.js: 300 s). 0 disables it.
    */
  def withRequestReadTimeoutMillis(millis: Int): HttpServerConfig =
    require(millis >= 0, "requestReadTimeoutMillis must be >= 0")
    copy(requestReadTimeoutMillis = Some(millis))

  def noRequestReadTimeout: HttpServerConfig = withRequestReadTimeoutMillis(0)

  /**
    * Close a connection whose response write makes no progress for this long, so a client that
    * stops reading can't hold the connection. Default: 30 s; disabled on Netty, which times each
    * write as a whole. 0 disables it. Ignored on Node.js.
    */
  def withWriteTimeoutMillis(millis: Int): HttpServerConfig =
    require(millis >= 0, "writeTimeoutMillis must be >= 0")
    copy(writeTimeoutMillis = Some(millis))

  def noWriteTimeout: HttpServerConfig = withWriteTimeoutMillis(0)

  /**
    * Close a kept-alive connection that waits this long for its next request. Default: 30 s
    * (Node.js: 5 s).
    */
  def withIdleTimeoutMillis(millis: Int): HttpServerConfig =
    require(millis > 0, "idleTimeoutMillis must be positive")
    copy(idleTimeoutMillis = Some(millis))

  /**
    * Decode request bodies sent with `Content-Encoding: gzip` or `deflate` before any filter or
    * handler sees them (the default), bounded by [[withMaxDecompressedRequestSize]]. Ignored on
    * Node.js, which never decodes them.
    */
  def withRequestDecompression: HttpServerConfig = copy(requestDecompression = Some(true))

  /**
    * Pass compressed request bodies to the handler as sent, e.g. to authenticate a request before
    * inflating it in a filter.
    */
  def noRequestDecompression: HttpServerConfig = copy(requestDecompression = Some(false))

  /** Maximum decoded size of a compressed request body (default: 64 MiB); larger ones get 413. */
  def withMaxDecompressedRequestSize(bytes: Int): HttpServerConfig =
    require(bytes > 0, "maxDecompressedRequestSize must be positive")
    copy(maxDecompressedRequestSize = Some(bytes))

  /**
    * Limit the number of concurrently open long-lived connections; more get 503. The built-in JVM
    * server and Scala Native count Server-Sent Events streams and WebSockets, Netty only
    * Server-Sent Events streams. Default: 256 (Scala Native: the worker threads minus a reserve of
    * up to 4). Ignored on Node.js.
    */
  def withMaxStreamingConnections(n: Int): HttpServerConfig =
    require(n > 0, "maxStreamingConnections must be positive")
    copy(maxStreamingConnections = Some(n))

  /**
    * How long `stop()` waits for in-flight requests before closing their connections. Idle
    * connections close at once. Default: 30 s. 0 closes every connection at once. Netty rounds it
    * up to whole seconds, at least 1. Ignored on Node.js.
    */
  def withShutdownTimeoutMillis(millis: Long): HttpServerConfig =
    require(millis >= 0, "shutdownTimeoutMillis must be >= 0")
    copy(shutdownTimeoutMillis = Some(millis))

  /**
    * Read the bodies of requests that match `isStreaming` as a stream rather than buffered, e.g.
    * large uploads:
    * {{{
    * Http.server
    *   .withStreamingRequests(req => req.method == HttpMethod.PUT && req.path.startsWith("/files/"))
    *   .withHandler { req =>
    *     val in = req.content.asInstanceOf[HttpContent.StreamContent].openStream
    *     ...
    *   }
    * }}}
    * `isStreaming` sees the request head (method, path, headers) before any body bytes are read,
    * and should depend on nothing else: a backend may call it more than once per request. Filters
    * run first, and a client that sent `Expect: 100-continue` uploads nothing until the handler
    * starts reading. Streamed bodies are not decompressed, are limited by
    * [[withMaxStreamingRequestSize]] instead of [[withMaxContentLength]], and each takes a slot of
    * [[withMaxStreamingConnections]] while its handler runs.
    *
    * The built-in JVM server and Scala Native stream the body from the socket. Netty and Node.js
    * buffer it within [[withMaxContentLength]] and pass the handler a stream over the buffered
    * bytes; Netty also sends `100 Continue` before filters run.
    */
  def withStreamingRequests(isStreaming: Request => Boolean): HttpServerConfig = copy(
    streamingRequests = Some(isStreaming)
  )

  def noStreamingRequests: HttpServerConfig = copy(streamingRequests = None)

  /** Maximum size of a streamed request body (default: 1 GiB); a larger one gets 413. */
  def withMaxStreamingRequestSize(bytes: Long): HttpServerConfig =
    require(bytes > 0, "maxStreamingRequestSize must be positive")
    copy(maxStreamingRequestSize = Some(bytes))

  /**
    * Close a connection whose streamed request body doesn't arrive in full within this time from
    * the end of its head (default: 1 hour). Each read also waits at most 30 s for more bytes. 0
    * disables the deadline.
    */
  def withStreamingRequestTimeoutMillis(millis: Long): HttpServerConfig =
    require(millis >= 0, "streamingRequestTimeoutMillis must be >= 0")
    copy(streamingRequestTimeoutMillis = Some(millis))

  def noStreamingRequestTimeout: HttpServerConfig = withStreamingRequestTimeoutMillis(0)

  /**
    * Add backend-only options: `Netty.options` on the JVM, `Native.options` on Scala Native. The
    * backend of their type applies them, in the order added; the others ignore them, so options for
    * several platforms can be passed to the same config.
    */
  def withBackend(options: ServerOptions): HttpServerConfig = copy(backendOptions =
    backendOptions :+ options
  )

  /**
    * Start the server on this platform's backend. On the JVM without uni-netty, the built-in server
    * needs JDK 24 or later and fails with `IllegalStateException` on older JDKs. On Scala.js the
    * bind is asynchronous: use [[startAndAwait]] or `whenReady` before reading `localPort`.
    */
  override def start(): HttpServer = HttpCompat.startServer(this)

end HttpServerConfig
