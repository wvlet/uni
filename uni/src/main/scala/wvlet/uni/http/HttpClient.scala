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
  * Synchronous HTTP client interface.
  *
  * Retry is enabled by default. Use `noRetry` to disable.
  *
  * Example:
  * {{{
  * // Create client via Http.client
  * val client = Http.client.newSyncClient
  *
  * // Simple request with default retry
  * val response = client.send(HttpRequest.get("/api/users"))
  *
  * // Disable retry for specific request
  * val response = client.noRetry.send(request)
  *
  * // Custom retry configuration
  * val response = client.withMaxRetry(5).send(request)
  * }}}
  */
trait HttpSyncClient extends AutoCloseable:
  def config: HttpClientConfig

  /**
    * Send an HTTP request and return the response. Retries automatically based on config.
    *
    * When the request has an event handler (`withEventHandler`), the handler's `onConnect` is
    * called with the final response. For a 2xx `text/event-stream` response, the events are then
    * delivered to `onEvent`, followed by `onCompletion` or `onError`. On platforms that stream the
    * body (JVM), this method returns once the response headers arrive and the events are delivered
    * on a background thread; the returned response has no content. A non-2xx response is returned
    * (or thrown) as usual, with its body, and is not delivered to `onEvent`.
    */
  def send(request: HttpRequest): HttpResponse

  /**
    * Like `send`, but stops reading once the body exceeds `config.maxResponseBytes`. A longer body
    * is cut to one byte more than that, or fails the request on Node.js.
    */
  private[uni] def sendCapped(request: HttpRequest): HttpResponse = send(request)

  /**
    * Return a new client with retry disabled
    */
  def noRetry: HttpSyncClient

  /**
    * Return a new client with specified max retry count
    */
  def withMaxRetry(maxRetries: Int): HttpSyncClient

  /**
    * Return a new client with specified config
    */
  def withConfig(config: HttpClientConfig): HttpSyncClient

  def close(): Unit = ()

end HttpSyncClient

/**
  * Asynchronous HTTP client interface using Rx.
  *
  * Retry is enabled by default. Use `noRetry` to disable.
  *
  * Example:
  * {{{
  * // Create client via Http.client
  * val client = Http.client.newAsyncClient
  *
  * // Simple async request
  * client.send(HttpRequest.get("/api/users"))
  *   .map(response => response.contentAsString)
  *   .run(println)
  *
  * // Disable retry
  * client.noRetry.send(request)
  * }}}
  */
trait HttpAsyncClient extends AutoCloseable:
  def config: HttpClientConfig

  /**
    * Send an HTTP request asynchronously, returning an Rx stream. Retries automatically based on
    * config.
    */
  def send(request: HttpRequest): Rx[HttpResponse]

  /**
    * Send an HTTP request and stream the response as an Rx of byte chunks
    */
  def sendStreaming(request: HttpRequest): Rx[Array[Byte]]

  /**
    * Send an HTTP request and stream the response as an Rx of byte chunks, reporting the response
    * status and headers first.
    *
    * `onResponse` is called with the status and headers (without the body) before any chunk. For a
    * non-2xx status, the Rx fails with an [[HttpException]] that carries the response and its body,
    * and emits no chunk. Redirects are followed as in [[send]], and `onResponse` gets only the
    * final response. The request is not retried.
    *
    * The default implementation buffers the body with [[send]] and emits it as one chunk. A client
    * that can read the body as it arrives overrides it, as Uni's own clients do.
    */
  def sendStreaming(request: HttpRequest, onResponse: HttpResponse => Unit): Rx[Array[Byte]] =
    HttpAsyncChannel.streamBuffered(send(request), onResponse)

  /**
    * Like `sendStreaming` with `onResponse`, but streams the body of a non-2xx response too, so the
    * caller can limit how much of it is read
    */
  private[uni] def streamAnyStatus(
      request: HttpRequest,
      onResponse: HttpResponse => Unit
  ): Rx[Array[Byte]] = send(request).flatMap(HttpAsyncChannel.streamBody(_, onResponse))

  /**
    * Send an HTTP request and stream the response as Server-Sent Events.
    *
    * This method:
    *   - Sets the Accept header to "text/event-stream" if not already set
    *   - Calls the request's eventHandler `onConnect` with the response status and headers
    *   - Streams the response body and parses it as SSE, calling `onEvent` for each event and
    *     `onCompletion` at the end of the stream
    *   - Fails with an [[HttpException]] carrying the response (status, headers, and error body)
    *     for a non-2xx status, after calling `onError`
    *   - Follows redirects as [[send]] does, and doesn't retry
    *   - Returns an Rx stream of parsed ServerSentEvent objects
    *
    * Example:
    * {{{
    * val handler = ServerSentEventHandler { event =>
    *   println(s"Received: \${event.data}")
    * }
    *
    * client.sendSSE(Request.get("/events").withEventHandler(handler))
    *   .run(event => println(event))
    * }}}
    */
  def sendSSE(request: HttpRequest): Rx[ServerSentEvent]

  /**
    * Return a new client with retry disabled
    */
  def noRetry: HttpAsyncClient

  /**
    * Return a new client with specified max retry count
    */
  def withMaxRetry(maxRetries: Int): HttpAsyncClient

  /**
    * Return a new client with specified config
    */
  def withConfig(config: HttpClientConfig): HttpAsyncClient

  def close(): Unit = ()

end HttpAsyncClient
