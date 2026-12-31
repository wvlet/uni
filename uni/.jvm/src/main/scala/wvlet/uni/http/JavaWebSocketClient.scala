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

import wvlet.uni.rx.Rx

import java.net.{URI, URISyntaxException}
import java.net.http.{HttpClient, HttpTimeoutException, WebSocket}
import java.time.Duration
import java.nio.ByteBuffer
import java.util.concurrent.{
  CompletableFuture,
  CompletionStage,
  Executors,
  ScheduledExecutorService,
  ScheduledFuture,
  TimeUnit
}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}
import scala.concurrent.{ExecutionContext, Promise}

/**
  * JVM WebSocket client backed by `java.net.http.WebSocket` (Java 11+), which performs the
  * handshake, masking, and framing. This adapter bridges the JDK listener/socket to the shared
  * [[WebSocketHandler]] / [[WebSocketContext]].
  *
  * @param connectTimeoutMillis
  *   the longest a connect may take, through the upgrade response (0: no limit)
  */
class JavaWebSocketClient(
    override val connectTimeoutMillis: Long = WebSocketClient.DefaultConnectTimeoutMillis
) extends WebSocketClient:
  require(connectTimeoutMillis >= 0, "connectTimeoutMillis must be >= 0")

  private given ExecutionContext = ExecutionContext.parasitic

  override def withConnectTimeoutMillis(millis: Long): JavaWebSocketClient = JavaWebSocketClient(
    millis
  )

  override def noConnectTimeout(): JavaWebSocketClient = withConnectTimeoutMillis(0)

  override def connect(
      request: Request,
      handler: WebSocketHandler,
      pingIntervalMillis: Int
  ): Rx[WebSocketContext] =
    val opened   = Promise[WebSocketContext]()
    val listener = JavaWebSocketListener(handler, request, opened, pingIntervalMillis)
    val builder  = JavaWebSocketClient.sharedHttpClient.newWebSocketBuilder()
    val uri      =
      try
        WebSocketClient
          .upgradeHeaders(request)
          .foreach((name, value) => builder.header(name, value))
        JavaWebSocketClient.parse(request.fullUri)
      catch
        case e: IllegalArgumentException =>
          return Rx.exception(e)
    // Bounds the TCP connect and the upgrade response; the JDK closes the connection when it fires.
    if connectTimeoutMillis > 0 then
      builder.connectTimeout(Duration.ofMillis(connectTimeoutMillis))
    builder
      .buildAsync(uri, listener)
      .exceptionally { e =>
        // buildAsync wraps the cause in a CompletionException.
        opened.tryFailure(
          JavaWebSocketClient.handshakeError(request, Option(e.getCause).getOrElse(e))
        )
        null
      }
    Rx.future(opened.future)

  end connect

end JavaWebSocketClient

object JavaWebSocketClient:
  // One HttpClient (and its thread pools) shared across all client instances — Http.webSocketClient
  // builds a new JavaWebSocketClient per call, so a per-instance HttpClient would leak threads.
  private lazy val sharedHttpClient: HttpClient = HttpClient.newHttpClient()

  // One daemon scheduler drives the heartbeat ticks for all client connections.
  private[http] lazy val heartbeatScheduler: ScheduledExecutorService = Executors
    .newSingleThreadScheduledExecutor { r =>
      val t = Thread(r, "uni-ws-client-heartbeat")
      t.setDaemon(true)
      t
    }

  /** The URI to connect to. The JDK's own errors for an invalid one quote the whole URL. */
  private def parse(uri: String): URI =
    def invalid(reason: String) = IllegalArgumentException(s"Invalid WebSocket URL: ${reason}")
    val parsed                  =
      try
        URI(uri)
      catch
        case e: URISyntaxException =>
          throw invalid(e.getReason)
    if !Seq("ws", "wss").exists(_.equalsIgnoreCase(parsed.getScheme)) then
      throw invalid("the scheme must be ws or wss")
    if parsed.getHost == null then
      throw invalid("it has no valid host")
    if parsed.getFragment != null then
      throw invalid("it must not have a fragment")
    parsed

  /**
    * A rejected upgrade as an [[HttpException]] carrying the response status, and a timed-out
    * connect as a [[HttpErrorCode.ConnectionTimeout]], as on Native, so a caller such as
    * [[WebSocketRelay]] can report them. A failed connect names the host and port.
    */
  private def handshakeError(request: Request, e: Throwable): Throwable =
    e match
      case h: java.net.http.WebSocketHandshakeException if h.getResponse != null =>
        val code = h.getResponse.statusCode()
        new HttpException(
          s"WebSocket upgrade rejected: ${code}",
          if code >= 500 then
            HttpErrorCode.ServerError
          else
            HttpErrorCode.ClientError
          ,
          Some(HttpStatus.ofCode(code)),
          cause = h
        )
      case t: HttpTimeoutException =>
        val target = HttpOrigin.hostAndPort(request.fullUri).getOrElse("the server")
        HttpException.connectionTimeout(s"WebSocket connect to ${target} timed out", t)
      case other =>
        JavaHttpChannelHelper.nameTarget(request, other)

end JavaWebSocketClient

/**
  * JDK `WebSocket.Listener` that reassembles message fragments and delivers them to a
  * [[WebSocketHandler]], guaranteeing `onClose` exactly once.
  */
private class JavaWebSocketListener(
    handler: WebSocketHandler,
    connectRequest: Request,
    opened: Promise[WebSocketContext],
    pingIntervalMillis: Int
) extends WebSocket.Listener:

  private val textBuffer   = StringBuilder()
  private val binaryBuffer = java.io.ByteArrayOutputStream()
  private val closeState   = WebSocketCloseState()
  private val closed       = AtomicBoolean(false)
  @volatile
  private var ctx: WebSocketContext = null

  // Heartbeat: the scheduler thread ticks, the listener thread records activity — onTick/onActivity
  // are lock-guarded (see WebSocketHeartbeat).
  private val heartbeat =
    if pingIntervalMillis > 0 then
      WebSocketHeartbeat()
    else
      null

  @volatile
  private var heartbeatFuture: ScheduledFuture[?] = null

  override def onOpen(webSocket: WebSocket): Unit =
    // Request all messages up front so the JDK keeps delivering without per-message request() calls.
    webSocket.request(Long.MaxValue)
    val c = JavaWebSocketContext(webSocket, connectRequest, closeState, () => notifyClose())
    ctx = c
    try
      handler.onOpen(c)
    catch
      case scala.util.control.NonFatal(e) =>
        WebSocketDispatcher.safeOnError(handler, c, e)
    opened.trySuccess(c)
    if heartbeat != null then
      heartbeatFuture = JavaWebSocketClient
        .heartbeatScheduler
        // Not at a fixed rate: after a pause of the process, overdue ticks would run back to back and
        // close the connection before the server can answer the ping
        .scheduleWithFixedDelay(
          () => tick(c),
          pingIntervalMillis.toLong,
          pingIntervalMillis.toLong,
          TimeUnit.MILLISECONDS
        )
      // Close the schedule-vs-cancel race: if notifyClose ran while we were scheduling (it saw a
      // null future and couldn't cancel), cancel here now that the future is assigned.
      if closed.get() then
        heartbeatFuture.cancel(false)

  private def tick(c: JavaWebSocketContext): Unit =
    try
      heartbeat.onTick() match
        case WebSocketHeartbeat.Decision.SendPing =>
          c.sendPing()
        case WebSocketHeartbeat.Decision.Close =>
          c.close(1011, "ping timeout")
        case WebSocketHeartbeat.Decision.Idle =>
          ()
    catch
      // The scheduler suppresses all future runs if a task throws — swallow so the heartbeat
      // keeps ticking (a transient send failure surfaces as a close via the JDK listener anyway).
      case scala.util.control.NonFatal(_) =>
        ()

  override def onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
    if heartbeat != null then
      heartbeat.onActivity()
    textBuffer.append(data)
    if last then
      val message = textBuffer.toString
      textBuffer.setLength(0)
      deliver(() => handler.onTextMessage(ctx, message))
    null

  override def onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage[?] =
    if heartbeat != null then
      heartbeat.onActivity()
    val chunk = new Array[Byte](data.remaining)
    data.get(chunk)
    binaryBuffer.write(chunk)
    if last then
      val message = binaryBuffer.toByteArray
      binaryBuffer.reset()
      deliver(() => handler.onBinaryMessage(ctx, message))
    null

  // The JDK answers the ping itself
  override def onPing(webSocket: WebSocket, message: ByteBuffer): CompletionStage[?] =
    if heartbeat != null then
      heartbeat.onActivity()
    null

  override def onPong(webSocket: WebSocket, message: ByteBuffer): CompletionStage[?] =
    if heartbeat != null then
      heartbeat.onActivity()
    null

  override def onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage[?] =
    closeState.record(statusCode, reason)
    notifyClose()
    null

  override def onError(webSocket: WebSocket, error: Throwable): Unit =
    // Transport/protocol errors map to onClose (not onError), matching the server backends — onError
    // is reserved for exceptions thrown by handler callbacks (see WebSocketDispatcher). A pre-open
    // failure still surfaces on the connect Rx via the promise.
    opened.tryFailure(error)
    notifyClose()

  private def deliver(action: () => Unit): Unit =
    try
      action()
    catch
      case scala.util.control.NonFatal(e) =>
        WebSocketDispatcher.safeOnError(handler, ctx, e)

  private def notifyClose(): Unit =
    if closed.compareAndSet(false, true) then
      if heartbeatFuture != null then
        heartbeatFuture.cancel(false)
      if ctx != null then
        closeState.notifyClose(handler, ctx)

end JavaWebSocketListener

/**
  * [[WebSocketContext]] over a JDK `java.net.http.WebSocket`. `request` is the connect request.
  * Sends are serialized through a future chain (the JDK forbids overlapping sends).
  */
private class JavaWebSocketContext(
    webSocket: WebSocket,
    override val request: Request,
    closeState: WebSocketCloseState,
    onAbort: () => Unit
) extends WebSocketContext:

  // The JDK WebSocket requires each send to complete before the next is issued (else it throws
  // IllegalStateException), so serialize sends through a single CompletableFuture chain. The
  // `exceptionally` keeps the chain alive after a failed send rather than wedging all later sends.
  private val sendLock                                = Object()
  private var sendChain: CompletableFuture[WebSocket] = CompletableFuture.completedFuture(webSocket)
  // Bytes in queued sends that haven't completed: the chain grows without limit when the server
  // stops reading, so abort the connection past MaxPendingWriteBytes.
  private val pendingBytes = AtomicLong(0)

  private def enqueue(bytes: Int)(send: WebSocket => CompletableFuture[WebSocket]): Unit =
    if pendingBytes.addAndGet(bytes) > WebSocketClose.MaxPendingWriteBytes then
      closeState.record(WebSocketClose.TryAgainLater, "send buffer full")
      webSocket.abort()
      // abort() doesn't call the listener, so deliver onClose here
      onAbort()
    else
      sendLock.synchronized {
        sendChain = sendChain
          .thenCompose(ws => send(ws))
          .handle { (_, _) =>
            pendingBytes.addAndGet(-bytes)
            webSocket
          }
      }

  override def send(text: String): Unit =
    enqueue(JavaWebSocketContext.utf8Length(text))(_.sendText(text, true))

  override def send(data: Array[Byte]): Unit =
    enqueue(data.length)(_.sendBinary(ByteBuffer.wrap(data), true))

  private[http] def sendPing(): Unit = enqueue(0)(_.sendPing(ByteBuffer.allocate(0)))

  override def close(): Unit = close(WebSocket.NORMAL_CLOSURE, "")

  override def close(statusCode: Int, reason: String): Unit =
    // A client may not send 1012-1014 (JDK `sendClose` rejects them), unlike a server.
    val code =
      WebSocketClose.sendableCode(statusCode) match
        case c if c >= 1012 && c <= 1014 =>
          WebSocketClose.InternalError
        case c =>
          c
    val text = WebSocketClose.truncateReason(reason)
    closeState.record(code, text)
    enqueue(0)(_.sendClose(code, text))

end JavaWebSocketContext

private object JavaWebSocketContext:
  /** The UTF-8 encoded length of `s`, without encoding it. */
  def utf8Length(s: String): Int =
    var n = 0
    var i = 0
    while i < s.length do
      val c = s.charAt(i)
      if c < 0x80 then
        n += 1
      else if c < 0x800 then
        n += 2
      else if Character.isHighSurrogate(c) && i + 1 < s.length &&
        Character.isLowSurrogate(s.charAt(i + 1))
      then
        n += 4
        i += 1
      else
        n += 3
      i += 1
    n
