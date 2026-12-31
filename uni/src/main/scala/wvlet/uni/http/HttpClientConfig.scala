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

import wvlet.uni.control.Retry
import wvlet.uni.control.Retry.RetryContext
import wvlet.uni.rx.Rx
import wvlet.uni.telemetry.Telemetry

/**
  * Configuration for HTTP clients. Includes channel factory for creating platform-specific clients.
  */
case class HttpClientConfig(
    baseUri: Option[String] = None,
    connectTimeoutMillis: Long = 30000,
    readTimeoutMillis: Long = 60000,
    followRedirects: Boolean = true,
    // None is the default of 10, which a browser replaces with its own limit
    redirectLimit: Option[Int] = None,
    // Upper bound on a single response size. Enforced only by the Node.js sync HTTP channel, which
    // must size a fixed SharedArrayBuffer up front, and by the internal sendCapped.
    maxResponseBytes: Int = 16 * 1024 * 1024,
    // Upper bound on one value of a streaming RPC response in binary frames, as sent. A larger one
    // fails the call before it is read. The whole stream has no limit.
    maxStreamValueBytes: Int = 16 * 1024 * 1024,
    retryContext: RetryContext =
      Retry
        .withBackOff(maxRetry = 3, initialIntervalMillis = 1000, maxIntervalMillis = 30000)
        .noRetryLogging,
    requestFilter: HttpRequest => HttpRequest = identity,
    asyncRequestFilter: Option[HttpRequest => Rx[HttpRequest]] = None,
    channelFactory: HttpChannelFactory = HttpClientConfig.NoOpChannelFactory,
    telemetry: Telemetry = Telemetry.noop
):
  def withBaseUri(uri: String): HttpClientConfig = copy(baseUri = Some(uri))
  def noBaseUri: HttpClientConfig                = copy(baseUri = None)

  /**
    * Limit the time to connect on the JVM and Scala Native. With 0, the JVM has no limit, and curl
    * on Scala Native uses its own, 300 seconds. `fetch` on Scala.js can't tell connecting from
    * waiting, so the read timeout covers both there, and this is the limit only when that is 0.
    */
  def withConnectTimeoutMillis(millis: Long): HttpClientConfig = copy(connectTimeoutMillis = millis)

  /**
    * Limit the wait for a response (0: no limit). The JVM and the async client on Scala.js wait
    * this long for the status and headers, and the body may take longer. Scala Native and the sync
    * client on Node.js limit the whole call. A streamed response has no limit on Scala Native.
    *
    * A read timeout fails with [[HttpErrorCode.ReadTimeout]]. The client retries it for GET, HEAD,
    * PUT, and DELETE only, since the server may have handled the request.
    */
  def withReadTimeoutMillis(millis: Long): HttpClientConfig = copy(readTimeoutMillis = millis)

  def withFollowRedirects: HttpClientConfig = copy(followRedirects = true)
  def noFollowRedirects: HttpClientConfig   = copy(followRedirects = false)

  /** True when the client follows a response of this status instead of returning it */
  private[http] def follows(status: HttpStatus): Boolean =
    followRedirects && status.isFollowableRedirect

  /** How many redirects the client follows, except in a browser without a limit set here */
  def maxRedirects: Int = redirectLimit.getOrElse(HttpClientConfig.DefaultMaxRedirects)

  /**
    * Fail after `max` redirects. A browser follows up to 20 redirects, which a page can't change,
    * so with a limit under 20 any redirect fails there.
    */
  def withMaxRedirects(max: Int): HttpClientConfig = copy(redirectLimit = Some(max))

  /** Use the default limit: 10, and in a browser its own limit of 20 */
  def noMaxRedirects: HttpClientConfig = copy(redirectLimit = None)

  def withMaxResponseBytes(bytes: Int): HttpClientConfig = copy(maxResponseBytes = bytes)

  def withMaxStreamValueBytes(bytes: Int): HttpClientConfig = copy(maxStreamValueBytes = bytes)

  def withRetryContext(ctx: RetryContext): HttpClientConfig = copy(retryContext = ctx)
  def noRetry: HttpClientConfig = copy(retryContext = retryContext.noRetry)

  def withRequestFilter(filter: HttpRequest => HttpRequest): HttpClientConfig = copy(requestFilter =
    filter
  )

  def addRequestFilter(filter: HttpRequest => HttpRequest): HttpClientConfig = copy(requestFilter =
    requestFilter.andThen(filter)
  )

  /**
    * A filter that may wait, such as one that refreshes an access token before attaching it. It
    * runs after `requestFilter`, once per attempt and per redirect (in a browser, once per
    * attempt), so a retried request gets a fresh value. The synchronous client waits for it on the
    * JVM and Scala Native and refuses it on Scala.js, which can't block; use the async client
    * there.
    */
  def withAsyncRequestFilter(filter: HttpRequest => Rx[HttpRequest]): HttpClientConfig = copy(
    asyncRequestFilter = Some(filter)
  )

  def noAsyncRequestFilter: HttpClientConfig = copy(asyncRequestFilter = None)

  def withChannelFactory(factory: HttpChannelFactory): HttpClientConfig = copy(channelFactory =
    factory
  )

  /**
    * Trace each call as a client span and send a W3C `traceparent` header to every host this client
    * calls. Retries and redirects are attempts of one span. The current span
    * ([[wvlet.uni.telemetry.Telemetry.currentSpan]]) is the parent, so calls made inside a traced
    * server request join its trace.
    */
  def withTelemetry(telemetry: Telemetry): HttpClientConfig = copy(telemetry = telemetry)
  def noTelemetry: HttpClientConfig                         = copy(telemetry = Telemetry.noop)

  def withMaxRetry(maxRetries: Int): HttpClientConfig = copy(retryContext =
    retryContext.withMaxRetry(maxRetries)
  )

  def resolveUri(uri: String): String =
    baseUri match
      case Some(base) if !uri.startsWith("http://") && !uri.startsWith("https://") =>
        if base.endsWith("/") && uri.startsWith("/") then
          s"${base.dropRight(1)}${uri}"
        else if !base.endsWith("/") && !uri.startsWith("/") then
          s"${base}/${uri}"
        else
          s"${base}${uri}"
      case _ =>
        uri

  /**
    * Create a new synchronous HTTP client with this configuration.
    */
  def newSyncClient: HttpSyncClient = DefaultHttpSyncClient(this, channelFactory.newChannel)

  /**
    * Create a new asynchronous HTTP client with this configuration.
    */
  def newAsyncClient: HttpAsyncClient = DefaultHttpAsyncClient(this, channelFactory.newAsyncChannel)

end HttpClientConfig

object HttpClientConfig:
  private val DefaultMaxRedirects = 10

  val default: HttpClientConfig = HttpClientConfig()

  /**
    * No-op channel factory used when no platform-specific implementation is available
    */
  private[http] object NoOpChannelFactory extends HttpChannelFactory:
    def newChannel: HttpChannel =
      throw NotImplementedError(
        "No HttpChannel implementation available. Import a platform-specific module."
      )

    def newAsyncChannel: HttpAsyncChannel =
      throw NotImplementedError(
        "No HttpAsyncChannel implementation available. Import a platform-specific module."
      )
