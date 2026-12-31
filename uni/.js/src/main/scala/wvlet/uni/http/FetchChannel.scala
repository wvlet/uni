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

import org.scalajs.dom.{Headers, ReadableStreamReader, RequestInit, RequestRedirect}
import wvlet.uni.rx.{Cancelable, OnCompletion, OnFailure, OnNext, Rx, RxEvent, RxSource}

import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.typedarray.*
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

/**
  * HTTP channel implementation using the Fetch API for Scala.js.
  *
  * This implementation supports only async operations since blocking is not possible in JavaScript.
  *
  * `DefaultHttpAsyncClient` follows redirects, except in a browser, which hides the status and
  * `Location` of a redirect. There `fetch` follows them itself, by the browser's rules. If the
  * caller turned redirects off or set a lower limit than the browser's, or the request carries an
  * API key, a redirect fails the request.
  */
class FetchChannel extends HttpAsyncChannel:
  private given ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.queue

  override def send(request: HttpRequest, config: HttpClientConfig): Rx[HttpResponse] =
    val future = fetch(request, config).flatMap { resp =>
      val head = readResponseHead(resp)
      resp.arrayBuffer().toFuture.map(buf => head.withContent(toContent(buf, head)))
    }

    Rx.future(future)

  end send

  override def sendStreaming(request: HttpRequest, config: HttpClientConfig): Rx[Array[Byte]] =
    streamAnyStatus(request, config, _ => ())

  override private[uni] def streamAnyStatus(
      request: HttpRequest,
      config: HttpClientConfig,
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] =
    streamResponse(request, config) { resp =>
      val head = readResponseHead(resp)
      if config.follows(head.status) then
        if resp.body != null then
          resp.body.cancel()
        Rx.exception(HttpException.fromResponse(head))
      else
        onResponse(head)
        readBody(resp)
    }

  /**
    * Stream the response body. Each subscription of the returned Rx sends the request, and
    * cancelling it before the body ends aborts that fetch, so the server sees the connection close.
    */
  override def sendStreaming(
      request: HttpRequest,
      config: HttpClientConfig,
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] =
    streamResponse(request, config) { resp =>
      val head = readResponseHead(resp)
      onResponse(head)
      if head.isSuccessful then
        readBody(resp)
      else
        Rx.future(resp.arrayBuffer().toFuture)
          .flatMap(buf =>
            Rx.exception(HttpException.fromResponse(head.withContent(toContent(buf, head))))
          )
    }

  end sendStreaming

  private def streamResponse(request: HttpRequest, config: HttpClientConfig)(
      read: org.scalajs.dom.Response => Rx[Array[Byte]]
  ): Rx[Array[Byte]] =
    // Each subscription sends its own request, so cancelling one doesn't abort another's
    Rx.single(())
      .flatMap { _ =>
        val controller = org.scalajs.dom.AbortController()
        Rx.future(fetch(request, config, controller))
          .flatMap { resp =>
            try
              read(resp)
            catch
              case NonFatal(e) =>
                // `onResponse` refused the response, so close the connection of the unread body
                controller.abort()
                Rx.exception(e)
          }
          .onCancel(controller.abort())
      }

  private def fetch(
      request: HttpRequest,
      config: HttpClientConfig,
      controller: org.scalajs.dom.AbortController = org.scalajs.dom.AbortController()
  ): Future[org.scalajs.dom.Response] =
    val init = buildRequestInit(request)
    init.signal = controller.signal
    val timeoutMillis = FetchChannel.timeoutMillis(config)
    var timedOut      = false
    val timer         =
      Option.when(timeoutMillis > 0)(
        js.timers
          .setTimeout(timeoutMillis.toDouble) {
            timedOut = true
            controller.abort()
          }
      )
    if FetchChannel.isBrowserFetch && FetchChannel.browserMayFollow(request, config) then
      init.redirect = RequestRedirect.follow
    org
      .scalajs
      .dom
      .fetch(request.fullUri, init)
      .toFuture
      .map { resp =>
        timer.foreach(js.timers.clearTimeout)
        if resp.`type`.asInstanceOf[String] == "opaqueredirect" then
          throw FetchChannel.hiddenRedirect(request, config)
        resp
      }
      .recover { case e: js.JavaScriptException =>
        timer.foreach(js.timers.clearTimeout)
        if timedOut then
          throw FetchChannel.readTimeout(FetchChannel.requestTarget(request, init), timeoutMillis)
        throw FetchChannel.nameTarget(request, init, e)
      }

  end fetch

  private def readResponseHead(resp: org.scalajs.dom.Response): HttpResponse =
    val headerBuilder = HttpMultiMap.newBuilder
    resp
      .headers
      .foreach { h =>
        headerBuilder.add(h(0), h(1))
      }
    Response(HttpStatus.ofCode(resp.status), headerBuilder.result())

  /** The body, with the content type of the response headers */
  private def toContent(buf: ArrayBuffer, head: HttpResponse): HttpContent = HttpContent.fromBytes(
    new Int8Array(buf).toArray,
    head.headers
  )

  private def readBody(resp: org.scalajs.dom.Response): Rx[Array[Byte]] =
    if resp.body == null then
      // No body, e.g., 204 No Content
      Rx.empty
    else
      FetchChannel.BodySource(resp.body.getReader())

  override def close(): Unit = ()

  private def buildRequestInit(request: HttpRequest): RequestInit =
    new RequestInit:
      method = request.method.name.asInstanceOf[org.scalajs.dom.HttpMethod]
      headers =
        new Headers(
          request
            .wireHeaders
            .entries
            .map { case (k, v) =>
              js.Array(k, v)
            }
            .toJSArray
        )
      // Redirects handled by DefaultHttpAsyncClient, except in a browser (see fetch)
      redirect = RequestRedirect.manual
      body =
        if request.content.isEmpty then
          js.undefined
        else
          request.content.toContentBytes.toTypedArray

end FetchChannel

private[http] object FetchChannel:
  /**
    * Reads a chunk only when its subscriber asks for the next one, so the server slows down while
    * the subscriber is paused
    */
  private class BodySource(reader: ReadableStreamReader[Uint8Array])(using ExecutionContext)
      extends RxSource[Array[Byte]]:
    override def parents: Seq[Rx[?]] = Seq.empty

    // Every event comes from the reader
    override def add(ev: RxEvent): Unit = ()

    // A cancel aborts the fetch, which ends a read that waits
    override def cancelNext(): Unit = ()

    // Frees the connection. No one is left to see an error of the cancel
    private[uni] override def abandon(): Unit = reader.cancel().toFuture.onComplete(_ => ())

    override def next: Rx[RxEvent] = Rx.AsyncOp[RxEvent](
      callback =>
        reader
          .read()
          .toFuture
          .onComplete { result =>
            val event = result.map { r =>
              if r.done then
                OnCompletion
              else
                OnNext(NodeBytes.toBytes(r.value.asInstanceOf[js.Dynamic]))
            }
            callback(Success(event.fold(OnFailure(_), identity)))
          }
        Cancelable.empty
      ,
      "FetchChannel.next"
    )

  end BodySource

  /**
    * The limit for connecting and waiting for the response, or 0 for none. `fetch` can't tell the
    * two apart.
    */
  def timeoutMillis(config: HttpClientConfig): Int =
    val millis =
      if config.readTimeoutMillis > 0 then
        config.readTimeoutMillis
      else
        config.connectTimeoutMillis
    // A timer takes an Int, and a Scala.js Long is an object, not a JS number
    millis.max(0L).min(Int.MaxValue.toLong).toInt

  def readTimeout(target: Option[String], timeoutMillis: Int): HttpException = HttpException
    .readTimeout(
      s"Request to ${target.getOrElse("the server")} timed out after ${timeoutMillis} ms"
    )

  /** The Fetch standard's limit, which a page can neither lower nor observe */
  private val BrowserMaxRedirects = 20

  /**
    * True when `fetch` is a browser's. Electron's renderers and workers can have Node integration,
    * which sets `process.versions.node`, but their `fetch` is Chromium's.
    */
  private def isBrowserFetch: Boolean =
    !NodeModules.isNode || {
      val processType: Any = js.Dynamic.global.process.`type`
      Set[Any]("renderer", "worker", "service-worker").contains(processType)
    }

  /**
    * The browser drops `Authorization` when a redirect leaves the origin (Chrome 119, Firefox 111,
    * and Safari 16.1 or later). Pages can't set `Cookie` or `Proxy-Authorization`. The browser
    * keeps an API key header, and the page can't tell where a redirect leads.
    */
  private def browserMayFollow(request: HttpRequest, config: HttpClientConfig): Boolean =
    config.followRedirects && config.redirectLimit.forall(_ >= BrowserMaxRedirects) &&
      apiKeyHeader(request).isEmpty

  private def apiKeyHeader(request: HttpRequest): Option[String] = HttpOrigin
    .apiKeyHeaders
    .find(request.header(_).isDefined)

  /**
    * The error of a `fetch` that got no response, naming the host and port, which `fetch` leaves
    * out. A cancelled or invalid request keeps its own error.
    */
  private def nameTarget(
      request: HttpRequest,
      init: RequestInit,
      e: js.JavaScriptException
  ): Throwable =
    e.exception match
      case error: js.Error if error.name != "AbortError" =>
        requestTarget(request, init) match
          case Some(target) =>
            HttpException.connectionFailed(
              s"Request to ${target} failed: ${describeError(error)}",
              e
            )
          case None =>
            e
      case _ =>
        e

  /**
    * The host and port that `fetch` tried. None for a request that it refuses to send. The
    * constructor checks that, and resolves a relative URL against the page.
    */
  private def requestTarget(request: HttpRequest, init: RequestInit): Option[String] =
    try
      HttpOrigin.hostAndPort(org.scalajs.dom.Request(request.fullUri, init).url)
    catch
      case _: js.JavaScriptException =>
        None

  /** The message and the cause of the error. Deno's message has the URL, so that is left out. */
  private def describeError(error: js.Error): String =
    def text(value: js.Any): Option[String] =
      (value: Any) match
        case s: String if s.nonEmpty && !s.contains("://") =>
          Some(s)
        case _ =>
          None
    val message = text(error.message).getOrElse(error.name)
    val cause   = error.asInstanceOf[js.Dynamic].cause
    val reason  =
      if js.isUndefined(cause) || cause == null then
        None
      else
        text(cause.message).orElse(text(cause.code))
    reason.fold(message)(r => s"${message} (${r})")

  private def hiddenRedirect(request: HttpRequest, config: HttpClientConfig): HttpException =
    val reason =
      if !config.followRedirects then
        "this client does not follow redirects, and a browser hides the redirect response"
      else
        apiKeyHeader(request) match
          case Some(name) =>
            s"a browser would send the ${name} header to any origin it leads to"
          case None =>
            s"a browser may follow up to ${BrowserMaxRedirects} redirects, more than " +
              s"maxRedirects (${config.maxRedirects}). Allow it with noMaxRedirects"
    HttpException(
      s"The server answered with a redirect: ${reason}",
      HttpErrorCode.UnexpectedResponse
    )

end FetchChannel
