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

import wvlet.uni.control.ResultClass.Failed

/**
  * Scala.js-specific HTTP compatibility layer. Returns empty classifiers since javax.net.ssl and
  * java.net are not available.
  */
private[http] object HttpCompat extends HttpCompatApi:

  override val defaultHttpChannelFactory: HttpChannelFactory = JSHttpChannelFactory

  override def startServer(config: HttpServerConfig): HttpServer =
    // Node has no backend-only options: all its settings are shared. It ignores the limits it has
    // no counterpart for (see HttpServerConfig)
    val base = NodeServerConfig()
    base
      .copy(
        name = config.name,
        host = config.host,
        port = config.port,
        handler = config.handler,
        filters = config.filters,
        webSocketRoutes = config.webSocketRoutes,
        allowedOrigins = config.allowedOrigins,
        allowedHosts = config.allowedHosts,
        detailedErrors = config.detailedErrors,
        maxContentLength = config.maxContentLength.getOrElse(base.maxContentLength),
        webSocketMaxFrameSize = config.webSocketMaxFrameSize.getOrElse(base.webSocketMaxFrameSize),
        webSocketPingIntervalMillis = config
          .webSocketPingIntervalMillis
          .getOrElse(base.webSocketPingIntervalMillis),
        maxHeaderSize = config.maxHeaderSize,
        requestReadTimeoutMillis = config.requestReadTimeoutMillis,
        idleTimeoutMillis = config.idleTimeoutMillis,
        streamingRequests = config.streamingRequests
      )
      .start()

  override def requireSynchronousBind(): Unit =
    throw UnsupportedOperationException(
      "A Node.js server isn't listening yet when start() returns, so start { server => ... } would stop it " +
        "too early. Use startAndAwait { server => rx }, or start() without a block"
    )

  override def sslExceptionClassifier: PartialFunction[Throwable, Failed] = PartialFunction.empty

  override def connectionExceptionClassifier: PartialFunction[Throwable, Failed] =
    PartialFunction.empty

  override def rootCauseExceptionClassifier: PartialFunction[Throwable, Failed] =
    HttpExceptionClassifier.rootCauseExceptionClassifierSimple

end HttpCompat
