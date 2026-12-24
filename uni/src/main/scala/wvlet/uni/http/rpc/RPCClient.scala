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
package wvlet.uni.http.rpc

import wvlet.uni.control.ErrorMessage
import wvlet.uni.http.*
import wvlet.uni.rx.Rx
import wvlet.uni.surface.{MethodSurface, Surface}
import wvlet.uni.weaver.WeaverConfig

/**
  * RPC client that dispatches method calls via HTTP using the same path/envelope convention as
  * RPCRouter. This is the client-side mirror of RPCRouter.
  *
  * An RPCClient holds only the method codecs of a service, so one instance can be shared by any
  * number of HTTP clients. Bind it to an HTTP client with [[newSyncClient]] or [[newAsyncClient]]
  * to make calls without passing the HTTP client every time:
  * {{{
  * class UserServiceClient(http: HttpSyncClient) extends UserService:
  *   private val rpc = RPCClient.of[UserService].newSyncClient(http)
  *   def getUser(id: Long): User = rpc.call("getUser", id)
  * }}}
  *
  * Calls take the method's arguments in declaration order, leaving out [[RequestAttributes]]
  * parameters, which the server fills in. A wrong number of arguments fails the call.
  */
class RPCClient(val serviceName: String, val codecs: Map[String, MethodCodec]):

  /**
    * Encode arguments and decode results with this config. It must match the server's
    * [[RPCRouter.withWeaverConfig]].
    */
  def withWeaverConfig(config: WeaverConfig): RPCClient = RPCClient(
    serviceName,
    codecs.map((name, codec) => name -> codec.withWeaverConfig(config))
  )

  /**
    * Bind this RPC client to a synchronous HTTP client.
    */
  def newSyncClient(client: HttpSyncClient): RPCSyncClient = RPCSyncClient(this, client)

  /**
    * Bind this RPC client to an asynchronous HTTP client.
    */
  def newAsyncClient(client: HttpAsyncClient): RPCAsyncClient = RPCAsyncClient(this, client)

  /**
    * Make a synchronous RPC call.
    *
    * @param client
    *   HTTP client to send the request
    * @param methodName
    *   Name of the RPC method
    * @param args
    *   Method arguments in order, without [[RequestAttributes]] parameters
    * @return
    *   Decoded return value
    */
  def callSync[A](client: HttpSyncClient, methodName: String, args: Seq[Any]): A =
    val codec = lookupCodec(methodName)
    val req   = buildRequest(methodName, codec, args)
    val resp  = client.send(req)
    decodeResponse(codec, resp).asInstanceOf[A]

  /**
    * Make an asynchronous RPC call.
    */
  def callAsync[A](client: HttpAsyncClient, methodName: String, args: Seq[Any]): Rx[A] =
    val codec = lookupCodec(methodName)
    val req   = buildRequest(methodName, codec, args)
    client.send(req).map(resp => decodeResponse(codec, resp).asInstanceOf[A])

  /**
    * Make a streaming RPC call: the returned Rx emits every value the server method's `Rx` emits,
    * as each arrives, and completes when the server's stream ends.
    *
    * The request accepts `text/event-stream` and then `application/x-uni-rpc-stream`, so
    * [[RPCDispatcher]] answers with binary frames, and a server of an older version with
    * Server-Sent Events. In binary frames, a value may have at most
    * `HttpClientConfig.maxStreamValueBytes`.
    *
    * A failure before the stream starts fails the Rx with the same `HttpException` a unary call
    * gets; a failure while streaming fails it with the server's [[ServiceException]]. A stream that
    * is cut fails with an `HttpException`; with Server-Sent Events, only if the HTTP client notices
    * the cut. The call is not retried, as a stream that has started cannot be replayed.
    */
  def streamAsync[A](client: HttpAsyncClient, methodName: String, args: Seq[Any]): Rx[A] =
    val codec = lookupCodec(methodName)
    val req   = buildRequest(methodName, codec, args).withAccept(RPCClient.StreamAccept)
    // The state of one run of the stream
    Rx.single(())
      .flatMap { _ =>
        var reader = Option.empty[RPCStreamReader]
        client
          .sendStreaming(
            req,
            response =>
              reader = Some(
                RPCStreamReader(
                  response.contentType,
                  codec,
                  s"${serviceName}.${methodName}",
                  client.config.maxStreamValueBytes
                )
              )
          )
          .recoverWith[Array[Byte]] {
            case _ if reader.exists(_.isEnded) =>
              // The end frame has arrived: nothing is missing
              Rx.empty
          }
          .transformFailure {
            // Each platform reports a cut connection with an exception of its own
            case e if reader.isDefined && !e.isInstanceOf[HttpException] =>
              HttpException.connectionFailed(s"The RPC stream was cut: ${ErrorMessage.of(e)}", e)
          }
          // The failure is reported; don't let the end of the body report another one
          .tapOnFailure(_ => reader = None)
          .map { chunk =>
            val part = reader.fold(RPCStreamPart.empty)(_.feed(chunk))
            if part.failure.isDefined then
              reader = None
            part
          }
          // Close the connection at the first failure: the server may send without an end
          .takeThrough(_.failure.isDefined)
          .concat(Rx.single(()).map(_ => reader.fold(RPCStreamPart.empty)(_.finish())))
          .flatMap(_.toRx)
      }
      .map(_.asInstanceOf[A])

  end streamAsync

  private def lookupCodec(methodName: String): MethodCodec = codecs.getOrElse(
    methodName,
    throw IllegalArgumentException(
      s"Unknown RPC method: ${serviceName}.${methodName}. Available: ${codecs.keys.mkString(", ")}"
    )
  )

  private def buildRequest(methodName: String, codec: MethodCodec, args: Seq[Any]): Request =
    Request.post(s"/${serviceName}/${methodName}").withJsonContent(codec.encodeParams(args))

  private def decodeResponse(codec: MethodCodec, resp: HttpResponse): Any =
    // The client returns an unfollowed redirect instead of throwing
    if !resp.isSuccessful then
      throw HttpException.fromResponse(resp)
    if codec.method.returnType.rawType == classOf[Unit] then
      ()
    else
      val json = resp.contentAsString.getOrElse(throw IllegalStateException("Empty response body"))
      codec.decodeResult(json)

end RPCClient

/**
  * An [[RPCClient]] bound to a synchronous HTTP client. Create one with
  * `RPCClient.of[A].newSyncClient(http)`.
  */
class RPCSyncClient(val rpcClient: RPCClient, val httpClient: HttpSyncClient):
  /**
    * Call an RPC method with its arguments in declaration order, and return the decoded result.
    */
  def call[A](methodName: String, args: Any*): A = rpcClient.callSync[A](
    httpClient,
    methodName,
    args
  )

/**
  * An [[RPCClient]] bound to an asynchronous HTTP client. Create one with
  * `RPCClient.of[A].newAsyncClient(http)`.
  */
class RPCAsyncClient(val rpcClient: RPCClient, val httpClient: HttpAsyncClient):
  /**
    * Call an RPC method with its arguments in declaration order, and return the decoded result as
    * an Rx.
    */
  def call[A](methodName: String, args: Any*): Rx[A] = rpcClient.callAsync[A](
    httpClient,
    methodName,
    args
  )

  /**
    * Call an RPC method and stream its results: the Rx emits each value the server's `Rx` emits, as
    * it arrives. See [[RPCClient.streamAsync]].
    */
  def stream[A](methodName: String, args: Any*): Rx[A] = rpcClient.streamAsync[A](
    httpClient,
    methodName,
    args
  )

object RPCClient:

  // SSE first: a server without binary frames reads only the first media type
  private val StreamAccept =
    s"${ContentType.TextEventStream.value}, ${ContentType.ApplicationRPCStream.value}"

  /**
    * Create an RPC client for a service trait.
    *
    * Uses Surface.of[T] and Surface.methodsOf[T] (inline macros) to extract method metadata at
    * compile time, the client-side mirror of RPCRouter.of[T].
    */
  inline def of[T]: RPCClient = build(Surface.of[T], Surface.methodsOf[T])

  /**
    * Build an RPCClient from Surface metadata. Prefer RPCClient.of[T] unless the Surface values are
    * already at hand.
    */
  def build(serviceSurface: Surface, methods: Seq[MethodSurface]): RPCClient =
    val filteredMethods = RPCMethodFilter.rpcMethods(methods)

    val codecs = filteredMethods.map(m => m.name -> MethodCodec(m)).toMap

    RPCClient(serviceSurface.fullName, codecs)

end RPCClient
