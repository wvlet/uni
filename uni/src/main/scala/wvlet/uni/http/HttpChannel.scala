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

/**
  * Low-level HTTP channel interface for platform-specific implementations.
  *
  * HttpChannel handles the actual HTTP communication. Platform-specific implementations (JVM,
  * Scala.js, Scala Native) should implement this interface.
  *
  * The high-level HttpSyncClient and HttpAsyncClient use HttpChannel internally to perform HTTP
  * requests, adding features like retry, redirect handling, and configuration management on top.
  *
  * Implementations:
  *   - JVM: URLConnection, OkHttp, Netty, etc.
  *   - Scala.js: Fetch API
  *   - Scala Native: libcurl
  */
trait HttpChannel extends AutoCloseable:
  /**
    * Send an HTTP request and return the response. This is the core method that platform
    * implementations must provide.
    *
    * This method should:
    *   - Establish connection to the server
    *   - Send request headers and body
    *   - Read response status, headers, and body
    *   - Handle connection timeouts and read timeouts
    *
    * This method should NOT:
    *   - Handle retries (done by HttpSyncClient/HttpAsyncClient)
    *   - Handle redirects (done by HttpSyncClient/HttpAsyncClient)
    *   - Apply default headers (done by HttpSyncClient/HttpAsyncClient)
    *
    * @param request
    *   the HTTP request to send
    * @param config
    *   client configuration for timeouts and other settings
    * @return
    *   the HTTP response
    * @throws HttpException
    *   on connection failure, timeout, or other errors
    */
  def send(request: HttpRequest, config: HttpClientConfig): HttpResponse

  /**
    * Like `send`, but stops reading once the body exceeds `config.maxResponseBytes`. A longer body
    * is cut to one byte more than that, or fails the request on Node.js. On the JVM and Scala
    * Native, `config.readTimeoutMillis` limits the whole call, body included.
    */
  private[uni] def sendCapped(request: HttpRequest, config: HttpClientConfig): HttpResponse = send(
    request,
    config
  )

  def close(): Unit = ()

end HttpChannel

/**
  * Asynchronous HTTP channel interface for platform-specific implementations.
  */
trait HttpAsyncChannel extends AutoCloseable:
  /**
    * Send an HTTP request asynchronously and return the response as an Rx stream.
    *
    * @param request
    *   the HTTP request to send
    * @param config
    *   client configuration for timeouts and other settings
    * @return
    *   Rx stream that emits the HTTP response
    */
  def send(request: HttpRequest, config: HttpClientConfig): Rx[HttpResponse]

  /**
    * Send an HTTP request and stream the response body as chunks.
    *
    * When `config.followRedirects` is set and the server answers with a redirect to follow (301,
    * 302, 303, 307, or 308), the stream fails with an [[HttpException]] that carries the response,
    * without emitting any chunk, and the client follows the redirect.
    *
    * @param request
    *   the HTTP request to send
    * @param config
    *   client configuration for timeouts and other settings
    * @return
    *   Rx stream that emits response body chunks
    */
  def sendStreaming(request: HttpRequest, config: HttpClientConfig): Rx[Array[Byte]]

  /**
    * Send an HTTP request and stream the response body as chunks, reporting the response status and
    * headers first.
    *
    * `onResponse` is called once with the status and headers (without the body) before any chunk is
    * emitted. For a non-2xx status, the error body is read fully and the stream fails with an
    * [[HttpException]] that carries the response, without emitting any chunk. The request is sent
    * once; no retry is applied.
    *
    * The default implementation buffers the body with `send` and emits it as a single chunk.
    * Platforms that can read the body incrementally should override it.
    *
    * @param request
    *   the HTTP request to send
    * @param config
    *   client configuration for timeouts and other settings
    * @param onResponse
    *   called with the response status and headers before the body is streamed
    * @return
    *   Rx stream that emits response body chunks
    */
  def sendStreaming(
      request: HttpRequest,
      config: HttpClientConfig,
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] = HttpAsyncChannel.streamBuffered(send(request, config), onResponse)

  /**
    * Like `sendStreaming` with `onResponse`, but streams the body of a non-2xx response too, so the
    * caller can limit how much of it is read. Only a redirect that `config` follows fails the
    * stream, with an [[HttpException]] that carries the response.
    */
  private[uni] def streamAnyStatus(
      request: HttpRequest,
      config: HttpClientConfig,
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] = send(request, config).flatMap { response =>
    if config.follows(response.status) then
      Rx.exception(HttpException.fromResponse(response))
    else
      HttpAsyncChannel.streamBody(response, onResponse)
  }

  def close(): Unit = ()

end HttpAsyncChannel

private[http] object HttpAsyncChannel:
  /** Emit the body of a buffered response as one chunk, after reporting its head. */
  def streamBuffered(
      response: Rx[HttpResponse],
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] = response.flatMap { response =>
    if response.isSuccessful then
      streamBody(response, onResponse)
    else
      onResponse(response.withContent(HttpContent.Empty))
      Rx.exception(HttpException.fromResponse(response))
  }

  /** Emit the body of a buffered response of any status as one chunk, after reporting its head. */
  def streamBody(response: HttpResponse, onResponse: HttpResponse => Unit): Rx[Array[Byte]] =
    onResponse(response.withContent(HttpContent.Empty))
    if response.content.isEmpty then
      Rx.empty
    else
      Rx.single(response.content.toContentBytes)

/**
  * Factory for creating platform-specific HttpChannel implementations.
  *
  * Platform-specific modules should provide an implementation of this trait.
  */
trait HttpChannelFactory:
  /**
    * Create a new synchronous HTTP channel
    */
  def newChannel: HttpChannel

  /**
    * Create a new asynchronous HTTP channel
    */
  def newAsyncChannel: HttpAsyncChannel

  /**
    * Create a WebSocket client. Platforms that don't yet implement one throw.
    */
  def newWebSocketClient: WebSocketClient =
    throw NotImplementedError("WebSocket client is not supported on this platform")
