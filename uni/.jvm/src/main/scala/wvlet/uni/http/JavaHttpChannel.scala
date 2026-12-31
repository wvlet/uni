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

import wvlet.uni.rx.{OnFailure, Rx, RxDeferred, RxScheduler}

import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpClient.Redirect
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.HttpClient
import java.net.http.HttpTimeoutException
import java.nio.channels.UnresolvedAddressException
import java.time.Duration
import java.util.concurrent.{
  CancellationException,
  CompletableFuture,
  CompletionException,
  ConcurrentHashMap,
  ExecutionException,
  Semaphore,
  TimeUnit
}
import java.util.function.Consumer
import java.util.zip.{GZIPInputStream, InflaterInputStream}
import scala.jdk.CollectionConverters.*

// Type alias to avoid confusion with java.net.http.HttpResponse
private[http] type JHttpResponse = java.net.http.HttpResponse[InputStream]

/**
  * Shared helper methods for Java HTTP channel implementations.
  */
private[http] object JavaHttpChannelHelper:
  def buildRequest(request: Request, config: HttpClientConfig): java.net.http.HttpRequest =
    val builder = java.net.http.HttpRequest.newBuilder(URI.create(request.fullUri))
    if config.readTimeoutMillis > 0 then
      builder.timeout(Duration.ofMillis(config.readTimeoutMillis))

    request
      .wireHeaders
      .entries
      .foreach { case (k, v) =>
        builder.setHeader(k, v)
      }

    builder.method(
      request.method.name,
      if request.content.isEmpty then
        BodyPublishers.noBody()
      else
        BodyPublishers.ofByteArray(request.content.toContentBytes)
    )

    builder.build()

  /**
    * Send a request, naming the host and port when the connection fails
    */
  def sendRequest(
      client: HttpClient,
      request: Request,
      httpRequest: java.net.http.HttpRequest
  ): JHttpResponse =
    try
      client.send(httpRequest, BodyHandlers.ofInputStream())
    catch
      case e: IOException =>
        throw nameTarget(request, e)

  /**
    * Wait for the response of a streaming request, naming the host and port when the connection
    * fails
    */
  def awaitResponse(
      client: HttpClient,
      request: Request,
      config: HttpClientConfig,
      transfer: StreamTransfer
  ): JHttpResponse =
    try
      transfer.await(client.sendAsync(buildRequest(request, config), BodyHandlers.ofInputStream()))
    catch
      case e: IOException =>
        throw nameTarget(request, e)

  /**
    * The JDK's connection errors don't say which server they are about, and most have no message.
    * Returns one of the same type that names the host and port, with `e` as its cause. A read
    * timeout becomes an [[HttpException]], as on the other platforms. Any other error is returned
    * as is.
    */
  def nameTarget(request: Request, e: Throwable): Throwable =
    def connectException(target: String): ConnectException =
      val reason =
        (Option(e.getMessage), e.getCause) match
          case (Some(message), _) =>
            s": ${message}"
          case (None, UnresolvedAddress()) =>
            ": the host name could not be resolved"
          case _ =>
            ""
      val ex = ConnectException(s"Failed to connect to ${target}${reason}")
      ex.initCause(e)
      ex

    e match
      case _: ConnectException | _: HttpConnectTimeoutException =>
        HttpOrigin.hostAndPort(request.fullUri).map(connectException) match
          case Some(ex) if e.isInstanceOf[HttpConnectTimeoutException] =>
            // The retry classifier looks for the ConnectException that the JDK puts under a timeout
            val timeout = HttpConnectTimeoutException(ex.getMessage)
            timeout.initCause(ex)
            timeout
          case Some(ex) =>
            ex
          case None =>
            e
      case t: HttpTimeoutException =>
        readTimeout(request, t)
      case c: CompletionException if c.getCause != null =>
        val cause = c.getCause
        val named = nameTarget(request, cause)
        if named eq cause then
          c
        else
          named
      case _ =>
        e

  end nameTarget

  def readTimeout(request: Request, e: HttpTimeoutException): HttpException =
    val target = HttpOrigin.hostAndPort(request.fullUri).getOrElse("the server")
    HttpException.readTimeout(s"Request to ${target} timed out: ${e.getMessage}", e)

  private object UnresolvedAddress:
    def unapply(e: Throwable): Boolean = Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(10)
      .exists(_.isInstanceOf[UnresolvedAddressException])

  /**
    * Read the response status and headers without consuming the body.
    */
  def readResponseHead(httpResponse: JHttpResponse): Response =
    val headerBuilder = HttpMultiMap.newBuilder
    httpResponse
      .headers()
      .map()
      .asScala
      .foreach { case (key, values) =>
        // Skip pseudo-headers (HTTP/2)
        if !key.startsWith(":") then
          values
            .asScala
            .foreach { v =>
              headerBuilder.add(key, v)
            }
      }
    Response(HttpStatus.ofCode(httpResponse.statusCode()), headerBuilder.result())

  /**
    * Open the response body, decompressing it according to Content-Encoding.
    */
  def openBody(head: Response, httpResponse: JHttpResponse): InputStream =
    head.headers.get(HttpHeader.ContentEncoding).map(_.toLowerCase) match
      case Some("gzip") =>
        GZIPInputStream(httpResponse.body())
      case Some("deflate") =>
        InflaterInputStream(httpResponse.body())
      case _ =>
        httpResponse.body()

  def readResponse(httpResponse: JHttpResponse): Response = readResponseBody(
    readResponseHead(httpResponse),
    httpResponse
  )

  def readResponseBody(
      head: Response,
      httpResponse: JHttpResponse,
      maxBytes: Int = Int.MaxValue
  ): Response =
    val inputStream = openBody(head, httpResponse)
    try
      // The body takes its content type from the response headers
      head.withContent(HttpContent.fromBytes(inputStream.readNBytes(maxBytes), head.headers))
    finally inputStream.close()

  /**
    * Stream chunks read from the input stream returned by `open`. Each subscription calls `open` on
    * the blocking scheduler, and one subscription's request is independent of another's. Chunks are
    * queued, so none is lost however late the subscriber reads them, and the reader waits while 64
    * of them are unread. An exception thrown by `open` fails the stream. Cancelling the
    * subscription before the body ends aborts the transfer through the given [[StreamTransfer]].
    */
  /** How many chunks of a streamed body may wait for its subscriber */
  private val MaxQueuedChunks = 64

  def streamChunks(open: StreamTransfer => InputStream): Rx[Array[Byte]] = Rx
    .single(())
    .flatMap { _ =>
      val source   = Rx.queue[Array[Byte]]()
      val transfer = StreamTransfer()
      val permits  = Semaphore(MaxQueuedChunks)

      def readAll(): Unit =
        try
          transfer.enter()
          val stream = transfer.register(open(transfer))
          try
            val buffer = new Array[Byte](8192)
            var len    = stream.read(buffer)
            while len != -1 do
              if len > 0 then
                // Interrupted by a cancel
                permits.acquire()
                source.put(java.util.Arrays.copyOf(buffer, len))
              len = stream.read(buffer)
            source.stop()
          finally
            stream.close()
        catch
          case _: Throwable if transfer.isCancelled =>
          // Cancelled: the abort's error has no one to report to
          case e: Throwable =>
            source.add(OnFailure(e))
        finally
          transfer.leave()

      RxScheduler.blocking.execute(() => readAll())
      source.onCancel(transfer.cancel()).tap(_ => permits.release())
    }

  end streamChunks

  def isEventStreamResponse(request: Request, head: Response): Boolean =
    request.eventHandler != ServerSentEventHandler.empty && head.isSuccessful &&
      head.contentType.exists(_.isEventStream)

end JavaHttpChannelHelper

/**
  * The in-flight state of one streamed response, so that a cancel from another thread can abort it.
  * Cancelling cancels the pending request, closes the body, and interrupts the reader thread while
  * it is inside the transfer (between `enter` and `leave`), since a blocked read may not notice the
  * closed body.
  */
private[http] class StreamTransfer:
  private var cancelled                     = false
  private var reader: Thread                = null
  private var pending: CompletableFuture[?] = null
  private var body: InputStream             = null

  def isCancelled: Boolean = synchronized(cancelled)

  def enter(): Unit = synchronized {
    if cancelled then
      throw CancellationException("The stream was cancelled")
    reader = Thread.currentThread()
  }

  def leave(): Unit =
    synchronized {
      reader = null
    }
    // Clear an interrupt from cancel() so it doesn't leak into the next task of the pooled thread
    Thread.interrupted()

  /**
    * Wait for the response of a request sent with `sendAsync`. Cancelling cancels the request.
    */
  def await[A](future: CompletableFuture[A]): A =
    synchronized {
      if cancelled then
        future.cancel(true)
      pending = future
    }
    try
      future.get()
    catch
      case e: ExecutionException if e.getCause != null =>
        throw e.getCause

  def register(in: InputStream): InputStream =
    val alreadyCancelled = synchronized {
      body = in
      cancelled
    }
    if alreadyCancelled then
      in.close()
      throw CancellationException("The stream was cancelled")
    in

  def cancel(): Unit =
    val (f, in) = synchronized {
      cancelled = true
      // A downstream `take(n)` cancels on the reader thread itself; interrupting it would fail the
      // subscriber's own blocking calls before the reader returns
      if reader != null && (reader ne Thread.currentThread()) then
        reader.interrupt()
      (pending, body)
    }
    if f != null then
      f.cancel(true)
    if in != null then
      try
        in.close()
      catch
        case _: Throwable =>
          ()

end StreamTransfer

/**
  * The JDK clients of a channel. The connect timeout belongs to a JDK client, while a channel gets
  * its configuration with each request, so there is one client for each timeout in use.
  */
private[http] class JavaHttpClients:
  private val clients = ConcurrentHashMap[Long, HttpClient]()

  def get(config: HttpClientConfig): HttpClient = clients.computeIfAbsent(
    config.connectTimeoutMillis.max(0),
    timeoutMillis =>
      val builder = HttpClient
        .newBuilder()
        .followRedirects(Redirect.NEVER) // The clients of uni follow redirects
      if timeoutMillis > 0 then
        builder.connectTimeout(Duration.ofMillis(timeoutMillis))
      builder.build()
  )

/**
  * Synchronous HTTP channel implementation using Java 11+ HttpClient.
  */
class JavaHttpChannel extends HttpChannel:
  import JavaHttpChannelHelper.*

  private val javaClients = JavaHttpClients()

  override def send(request: Request, config: HttpClientConfig): Response =
    val httpReq  = buildRequest(request, config)
    val httpResp = sendRequest(javaClients.get(config), request, httpReq)
    val head     = readResponseHead(httpResp)
    if isEventStreamResponse(request, head) then
      // Leave the event stream unread; the client dispatches the events to the request's handler
      head.withEvents(
        ServerSentEventParser.parseStream(streamChunks(_ => openBody(head, httpResp)))
      )
    else
      readResponseBody(head, httpResp)

  override private[uni] def sendCapped(request: Request, config: HttpClientConfig): Response =
    val start    = System.nanoTime()
    val httpResp = sendRequest(javaClients.get(config), request, buildRequest(request, config))
    // The timeout of the request ends with the response head, so limit the rest of the call here.
    // A read that waits for more of the body ends when another thread closes it
    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    val timer   = CompletableFuture[Unit]()
    if config.readTimeoutMillis > 0 then
      timer
        .orTimeout((config.readTimeoutMillis - elapsed).max(1), TimeUnit.MILLISECONDS)
        .whenComplete { (_, e) =>
          if e != null then
            httpResp.body().close()
        }
    def timeout: HttpException = readTimeout(
      request,
      HttpTimeoutException(s"the response took longer than ${config.readTimeoutMillis} ms")
    )
    try
      val head = readResponseHead(httpResp)
      val resp = readResponseBody(head, httpResp, config.maxResponseBytes + 1)
      // False when the timer ended the read
      if !timer.complete(()) then
        throw timeout
      resp
    catch
      case e: IOException if !timer.complete(()) =>
        throw timeout
    finally
      timer.complete(())

  end sendCapped

  override def close(): Unit = ()

end JavaHttpChannel

/**
  * Asynchronous HTTP channel implementation using Java 11+ HttpClient.
  */
class JavaHttpAsyncChannel extends HttpAsyncChannel:
  import JavaHttpChannelHelper.*

  private val javaClients = JavaHttpClients()

  override def send(request: Request, config: HttpClientConfig): Rx[Response] =
    val deferred = RxDeferred[Response]()

    try
      val httpReq = buildRequest(request, config)
      javaClients
        .get(config)
        .sendAsync(httpReq, BodyHandlers.ofInputStream())
        .thenAccept(
          new Consumer[JHttpResponse]:
            override def accept(r: JHttpResponse): Unit =
              try
                val resp = readResponse(r)
                deferred.complete(resp).run()
              catch
                case e: Throwable =>
                  deferred.completeWithError(e).run()
        )
        .exceptionally { (ex: Throwable) =>
          deferred.completeWithError(nameTarget(request, ex)).run()
          null
        }
    catch
      case e: Throwable =>
        deferred.completeWithError(e).run()

    deferred.get

  override def sendStreaming(request: Request, config: HttpClientConfig): Rx[Array[Byte]] =
    streamChunks { transfer =>
      val httpResp = awaitResponse(javaClients.get(config), request, config, transfer)
      if config.follows(HttpStatus.ofCode(httpResp.statusCode())) then
        httpResp.body().close()
        throw HttpException.fromResponse(readResponseHead(httpResp))
      httpResp.body()
    }

  override def sendStreaming(
      request: Request,
      config: HttpClientConfig,
      onResponse: Response => Unit
  ): Rx[Array[Byte]] = streamChunks { transfer =>
    val httpResp = awaitResponse(javaClients.get(config), request, config, transfer)
    val head     = readResponseHead(httpResp)
    try
      onResponse(head)
      if head.isSuccessful then
        openBody(head, httpResp)
      else
        throw HttpException.fromResponse(readResponseBody(head, httpResp))
    catch
      case e: Throwable =>
        httpResp.body().close()
        throw e
  }

  override private[uni] def streamAnyStatus(
      request: Request,
      config: HttpClientConfig,
      onResponse: Response => Unit
  ): Rx[Array[Byte]] = streamChunks { transfer =>
    val httpResp = awaitResponse(javaClients.get(config), request, config, transfer)
    val head     = readResponseHead(httpResp)
    try
      if config.follows(head.status) then
        throw HttpException.fromResponse(head)
      onResponse(head)
      openBody(head, httpResp)
    catch
      case e: Throwable =>
        httpResp.body().close()
        throw e
  }

  override def close(): Unit = ()

end JavaHttpAsyncChannel
