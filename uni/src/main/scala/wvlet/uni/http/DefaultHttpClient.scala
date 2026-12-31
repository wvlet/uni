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

import wvlet.uni.control.ResultClass
import wvlet.uni.control.Retry
import wvlet.uni.rx.OnCompletion
import wvlet.uni.rx.OnFailure
import wvlet.uni.rx.OnError
import wvlet.uni.rx.OnNext
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxRunner
import wvlet.uni.io.FileSystem
import wvlet.uni.telemetry.Telemetry

import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NonFatal
import scala.util.{Failure, Success}

/**
  * Default synchronous HTTP client implementation that wraps an HttpChannel with retry and redirect
  * handling.
  */
private[http] class DefaultHttpSyncClient(val config: HttpClientConfig, channel: HttpChannel)
    extends HttpSyncClient:

  override def send(request: HttpRequest): HttpResponse =
    if config.asyncRequestFilter.isDefined && (FileSystem.isNode || FileSystem.isBrowser) then
      throw UnsupportedOperationException(
        "An async request filter needs the async HTTP client on Scala.js, which can't block"
      )
    val prepared = prepareRequest(request)
    if config.telemetry.isEnabled then
      val trace = HttpClientTrace.start(config.telemetry, prepared, Telemetry.currentContext)
      try
        val response = sendTraced(trace)
        trace.finish(response)
        response
      catch
        case e: Throwable =>
          trace.fail(e)
          throw e
    else
      sendTraced(HttpClientTrace.none(prepared))

  override private[uni] def sendCapped(request: HttpRequest): HttpResponse =
    val capped =
      new HttpChannel:
        override def send(request: HttpRequest, config: HttpClientConfig): HttpResponse = channel
          .sendCapped(request, config)
    DefaultHttpSyncClient(config, capped).send(request)

  private def sendTraced(trace: HttpClientTrace): HttpResponse =
    val resolvedRequest = trace.request
    val response        = sendWithRedirectHandling(resolvedRequest, redirectCount = 0, trace)
    if resolvedRequest.eventHandler != ServerSentEventHandler.empty then
      dispatchEvents(resolvedRequest.eventHandler, response)
      // The handler consumes the events; a streamed body cannot be read twice
      response.withEvents(Rx.empty)
    else
      response

  private def prepareRequest(request: HttpRequest): HttpRequest =
    val uri = config.resolveUri(request.uri)
    config.requestFilter(request.withUri(uri))

  /**
    * Report the final response to the request's event handler. For a 2xx event stream, the events
    * are dispatched as they arrive when the channel streams them (returning before the stream
    * ends), or before returning when the channel buffered the body.
    */
  private def dispatchEvents(handler: ServerSentEventHandler, response: HttpResponse): Unit =
    handler.onConnect(response)
    if response.isSuccessful && response.contentType.exists(_.isEventStream) then
      val events =
        if response.content.isEmpty then
          response.events
        else
          Rx.fromSeq(ServerSentEventParser.parse(response.content.toContentString))
      RxRunner.run(events) {
        case OnNext(event) =>
          handler.onEvent(event.asInstanceOf[ServerSentEvent])
        case OnFailure(e) =>
          handler.onError(e)
        case OnCompletion =>
          handler.onCompletion()
      }

  private def sendWithRedirectHandling(
      request: HttpRequest,
      redirectCount: Int,
      trace: HttpClientTrace
  ): HttpResponse =
    val response = sendWithRetry(request, trace)

    if config.follows(response.status) then
      handleRedirect(request, response, redirectCount, trace)
    else
      response

  private def sendWithRetry(request: HttpRequest, trace: HttpClientTrace): HttpResponse =
    val retryContext = config
      .retryContext
      .withResultClassifier[HttpResponse](HttpExceptionClassifier.classifyHttpResponse)
      .withErrorClassifier(HttpExceptionClassifier.classifyExecutionFailure(_, request))

    try
      retryContext.run {
        trace.onAttempt()
        val filtered = config.asyncRequestFilter.fold(request)(f => f(request).await)
        channel.send(filtered, config)
      }
    catch
      case e: Retry.MaxRetryException =>
        throw HttpMaxRetryException.fromCause(e.retryContext, e.retryContext.lastError)

  private def handleRedirect(
      originalRequest: HttpRequest,
      response: HttpResponse,
      redirectCount: Int,
      trace: HttpClientTrace
  ): HttpResponse =
    DefaultHttpClient.nextRequest(config, originalRequest, response, redirectCount) match
      case Right(next) =>
        sendWithRedirectHandling(next, redirectCount + 1, trace)
      case Left(e) =>
        throw e

  end handleRedirect

  override def noRetry: HttpSyncClient = DefaultHttpSyncClient(config.noRetry, channel)

  override def withMaxRetry(maxRetries: Int): HttpSyncClient = DefaultHttpSyncClient(
    config.withMaxRetry(maxRetries),
    channel
  )

  override def withConfig(newConfig: HttpClientConfig): HttpSyncClient = DefaultHttpSyncClient(
    newConfig,
    channel
  )

  override def close(): Unit = channel.close()

end DefaultHttpSyncClient

/**
  * Default asynchronous HTTP client implementation that wraps an HttpAsyncChannel with retry and
  * redirect handling.
  */
private[http] class DefaultHttpAsyncClient(val config: HttpClientConfig, channel: HttpAsyncChannel)
    extends HttpAsyncClient:

  override def send(request: HttpRequest): Rx[HttpResponse] =
    val resolvedRequest = prepareRequest(request)
    if config.telemetry.isEnabled then
      traced(resolvedRequest) { trace =>
        sendWithRedirectHandling(trace.request, redirectCount = 0, trace).transformTry {
          case s @ Success(response) =>
            trace.finish(response)
            s
          case f @ Failure(e) =>
            trace.fail(e)
            f
        }
      }
    else
      sendWithRedirectHandling(
        resolvedRequest,
        redirectCount = 0,
        HttpClientTrace.none(resolvedRequest)
      )

  override def sendStreaming(request: HttpRequest): Rx[Array[Byte]] =
    streaming(request)((trace, req) =>
      streamWithRedirects(req, redirectCount = 0, trace)(channel.sendStreaming(_, config))
    )

  override def sendStreaming(
      request: HttpRequest,
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] =
    streaming(request)((trace, req) =>
      streamWithHead(
        req,
        trace,
        response =>
          trace.onResponse(response)
          onResponse(response)
      )
    )

  override private[uni] def streamAnyStatus(
      request: HttpRequest,
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] =
    streaming(request)((trace, req) =>
      streamWithRedirects(req, redirectCount = 0, trace)(
        channel.streamAnyStatus(
          _,
          config,
          response =>
            trace.onResponse(response)
            onResponse(response)
        )
      )
    )

  /** Prepare a streaming request and trace it when telemetry is enabled */
  private def streaming[A](request: HttpRequest)(
      body: (HttpClientTrace, HttpRequest) => Rx[A]
  ): Rx[A] =
    val resolvedRequest = prepareRequest(request)
    if config.telemetry.isEnabled then
      traced(resolvedRequest)(trace => trace.endWithStream(body(trace, trace.request)))
    else
      body(HttpClientTrace.none(resolvedRequest), resolvedRequest)

  /** Stream the body, reporting the head of the response that isn't followed */
  private def streamWithHead(
      request: HttpRequest,
      trace: HttpClientTrace,
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] =
    streamWithRedirects(request, redirectCount = 0, trace)(
      channel.sendStreaming(
        _,
        config,
        response =>
          if !config.follows(response.status) then
            onResponse(response)
      )
    )

  /**
    * Stream the response of `request`, following redirects by the rules of [[send]]. A channel ends
    * a redirected stream with an HttpException that carries the redirect, before any chunk.
    */
  private def streamWithRedirects(request: HttpRequest, redirectCount: Int, trace: HttpClientTrace)(
      stream: HttpRequest => Rx[Array[Byte]]
  ): Rx[Array[Byte]] =
    trace.onAttempt()
    applyAsyncFilter(request).flatMap { filtered =>
      stream(filtered).recoverWith {
        case e: HttpException if e.response.exists(r => config.follows(r.status)) =>
          DefaultHttpClient.nextRequest(config, request, e.response.get, redirectCount) match
            case Right(next) =>
              streamWithRedirects(next, redirectCount + 1, trace)(stream)
            case Left(e) =>
              Rx.exception(e)
      }
    }

  /**
    * Start the client span when the returned Rx runs, with the span current on the calling thread
    * as its parent. Running the Rx again makes a new call, so it gets a new span.
    */
  private def traced[A](request: HttpRequest)(body: HttpClientTrace => Rx[A]): Rx[A] =
    val parent = Telemetry.currentContext
    Rx.single(())
      .flatMap { _ =>
        val trace = HttpClientTrace.start(config.telemetry, request, parent)
        val rx    =
          try
            body(trace)
          catch
            case NonFatal(e) =>
              trace.fail(e)
              Rx.exception(e)
        rx.onCancel(trace.end())
      }

  override def sendSSE(request: HttpRequest): Rx[ServerSentEvent] =
    // Ensure Accept header is set for SSE
    val sseRequest =
      if request.hasHeader(HttpHeader.Accept) then
        request
      else
        request.withAcceptEventStream

    streaming(sseRequest)((trace, req) => sseEvents(req, trace))

  end sendSSE

  private def sseEvents(request: HttpRequest, trace: HttpClientTrace): Rx[ServerSentEvent] =
    val handler = request.eventHandler
    // An error does not end the stream, so its completion may follow. It was reported already
    val failed = AtomicBoolean(false)
    // Not retried: a stream that has started cannot be replayed without sending the request again.
    // UTF-8 is used per the SSE specification.
    val chunks = streamWithHead(
      request,
      trace,
      response =>
        // The stream may be run again
        failed.set(false)
        trace.onResponse(response)
        handler.onConnect(response)
    )
    ServerSentEventParser
      .parseStream(chunks)
      .tap(handler.onEvent)
      .tapOnFailure { e =>
        failed.set(true)
        handler.onError(e)
      }
      .concat(
        Rx.fromSeq {
          if !failed.get() then
            handler.onCompletion()
          Seq.empty
        }
      )

  end sseEvents

  private def prepareRequest(request: HttpRequest): HttpRequest =
    val uri = config.resolveUri(request.uri)
    config.requestFilter(request.withUri(uri))

  private def applyAsyncFilter(request: HttpRequest): Rx[HttpRequest] =
    config.asyncRequestFilter.fold(Rx.single(request))(f => f(request))

  private def sendWithRedirectHandling(
      request: HttpRequest,
      redirectCount: Int,
      trace: HttpClientTrace
  ): Rx[HttpResponse] = sendWithRetry(request, trace).flatMap { response =>
    if config.follows(response.status) then
      handleRedirect(request, response, redirectCount, trace)
    else
      Rx.single(response)
  }

  private def sendWithRetry(request: HttpRequest, trace: HttpClientTrace): Rx[HttpResponse] =
    val retryContext = config
      .retryContext
      .withResultClassifier[HttpResponse](HttpExceptionClassifier.classifyHttpResponse)
      .withErrorClassifier(HttpExceptionClassifier.classifyExecutionFailure(_, request))

    retryContext
      .runAsyncWithContext(request) {
        trace.onAttempt()
        applyAsyncFilter(request).flatMap(channel.send(_, config))
      }
      .recover { case e: Retry.MaxRetryException =>
        throw HttpMaxRetryException.fromCause(e.retryContext, e.retryContext.lastError)
      }

  private def handleRedirect(
      originalRequest: HttpRequest,
      response: HttpResponse,
      redirectCount: Int,
      trace: HttpClientTrace
  ): Rx[HttpResponse] =
    DefaultHttpClient.nextRequest(config, originalRequest, response, redirectCount) match
      case Right(next) =>
        sendWithRedirectHandling(next, redirectCount + 1, trace)
      case Left(e) =>
        Rx.exception(e)

  override def noRetry: HttpAsyncClient = DefaultHttpAsyncClient(config.noRetry, channel)

  override def withMaxRetry(maxRetries: Int): HttpAsyncClient = DefaultHttpAsyncClient(
    config.withMaxRetry(maxRetries),
    channel
  )

  override def withConfig(newConfig: HttpClientConfig): HttpAsyncClient = DefaultHttpAsyncClient(
    newConfig,
    channel
  )

  override def close(): Unit = channel.close()

end DefaultHttpAsyncClient

private[http] object DefaultHttpClient:
  /** The request that follows the redirect `response`, or why it can't be followed */
  def nextRequest(
      config: HttpClientConfig,
      original: HttpRequest,
      response: HttpResponse,
      redirectCount: Int
  ): Either[HttpException, HttpRequest] =
    if redirectCount >= config.maxRedirects then
      Left(
        HttpException(
          s"Too many redirects (max: ${config.maxRedirects})",
          HttpErrorCode.TooManyRedirects
        )
      )
    else
      response
        .location
        .map(redirectRequest(original, response.status, _))
        .toRight(
          HttpException("Redirect response missing Location header", HttpErrorCode.InvalidResponse)
        )

  /**
    * The request that follows a redirect. As in the Fetch standard, a POST answered with 301/302
    * and any method but GET or HEAD answered with 303 become a GET without the body.
    */
  def redirectRequest(original: HttpRequest, status: HttpStatus, location: String): HttpRequest =
    val next      = HttpOrigin.redirectRequest(original, location)
    val changeGet =
      status match
        case HttpStatus.MovedPermanently_301 | HttpStatus.Found_302 =>
          original.method == HttpMethod.POST
        case HttpStatus.SeeOther_303 =>
          original.method != HttpMethod.GET && original.method != HttpMethod.HEAD
        case _ =>
          false
    if changeGet then
      bodyHeaders.foldLeft(next.withMethod(HttpMethod.GET).withContent(HttpContent.Empty))((r, h) =>
        r.removeHeader(h)
      )
    else
      next

  private val bodyHeaders = Seq(
    HttpHeader.ContentType,
    HttpHeader.ContentLength,
    HttpHeader.ContentEncoding,
    HttpHeader.ContentLanguage,
    HttpHeader.ContentLocation
  )

end DefaultHttpClient

private[http] object DefaultHttpSyncClient:
  def apply(config: HttpClientConfig, channel: HttpChannel): DefaultHttpSyncClient =
    new DefaultHttpSyncClient(config, channel)

private[http] object DefaultHttpAsyncClient:
  def apply(config: HttpClientConfig, channel: HttpAsyncChannel): DefaultHttpAsyncClient =
    new DefaultHttpAsyncClient(config, channel)
