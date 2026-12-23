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

import org.scalajs.dom.{Headers, RequestInit, RequestRedirect}
import wvlet.uni.rx.{Rx, RxVar}

import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.typedarray.*
import scala.util.{Failure, Success}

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
    streamResponse(request, config) { (resp, source) =>
      val head = readResponseHead(resp)
      if config.follows(head.status) then
        if resp.body != null then
          resp.body.cancel()
        source.setException(HttpException.fromResponse(head))
      else
        readChunks(resp, source)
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
    streamResponse(request, config) { (resp, source) =>
      val head = readResponseHead(resp)
      onResponse(head)
      if head.isSuccessful then
        readChunks(resp, source)
      else
        resp
          .arrayBuffer()
          .toFuture
          .onComplete {
            case Success(buf) =>
              source.setException(
                HttpException.fromResponse(head.withContent(toContent(buf, head)))
              )
            case Failure(e) =>
              source.setException(e)
          }
    }

  end sendStreaming

  private def streamResponse(request: HttpRequest, config: HttpClientConfig)(
      onFetched: (org.scalajs.dom.Response, RxVar[Option[Array[Byte]]]) => Unit
  ): Rx[Array[Byte]] =
    // Each subscription sends its own request, so cancelling one doesn't abort another's
    Rx.single(())
      .flatMap { _ =>
        val source     = Rx.variable[Option[Array[Byte]]](None)
        val controller = org.scalajs.dom.AbortController()
        var started    = false

        def start(): Unit = fetch(request, config, Some(controller.signal)).onComplete {
          case _ if controller.signal.aborted =>
          // Cancelled: the AbortError has no one to report to
          case Failure(e) =>
            source.setException(e)
          case Success(resp) =>
            try
              onFetched(resp, source)
            catch
              case e: Throwable =>
                source.setException(e)
        }

        source
          .tap { chunk =>
            // RxVar emits its current value (None) right after registering a subscriber, so the
            // request starts only once someone listens and no chunk is lost
            if chunk.isEmpty && !started then
              started = true
              start()
          }
          .onCancel(controller.abort())
          .filter(_.isDefined)
          .map(_.get)
      }

  end streamResponse

  private def fetch(
      request: HttpRequest,
      config: HttpClientConfig,
      signal: Option[org.scalajs.dom.AbortSignal] = None
  ): Future[org.scalajs.dom.Response] =
    val init = buildRequestInit(request)
    if FetchChannel.isBrowserFetch && FetchChannel.browserMayFollow(request, config) then
      init.redirect = RequestRedirect.follow
    signal.foreach(s => init.signal = s)
    org
      .scalajs
      .dom
      .fetch(request.fullUri, init)
      .toFuture
      .map { resp =>
        if resp.`type`.asInstanceOf[String] == "opaqueredirect" then
          throw FetchChannel.hiddenRedirect(request, config)
        resp
      }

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

  private def readChunks(resp: org.scalajs.dom.Response, source: RxVar[Option[Array[Byte]]]): Unit =
    if resp.body == null then
      // No body, e.g., 204 No Content
      source.stop()
    else
      readBody(resp, source)

  private def readBody(resp: org.scalajs.dom.Response, source: RxVar[Option[Array[Byte]]]): Unit =
    val reader = resp.body.getReader()

    def process(): Unit = reader
      .read()
      .toFuture
      .onComplete {
        case Failure(e) =>
          reader.releaseLock()
          source.setException(e)
        case Success(result) =>
          if result.done then
            reader.releaseLock()
            source.stop()
          else
            try
              val chunk = NodeBytes.toBytes(result.value.asInstanceOf[js.Dynamic])
              source.set(Some(chunk))
              process()
            catch
              case e: Throwable =>
                reader.releaseLock()
                source.setException(e)
      }

    process()

  end readBody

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
