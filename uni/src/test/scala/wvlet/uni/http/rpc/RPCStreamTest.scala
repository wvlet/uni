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

import wvlet.uni.http.*
import wvlet.uni.rx.{OnCompletion, OnFailure, OnError, OnNext, Rx, RxRunner, RxStream}
import wvlet.uni.test.UniTest

trait CountApi:
  def countTo(n: Int): Rx[Int]
  def failAfter(n: Int): Rx[Int]
  def answer(): Int
  def letters(word: String): RxStream[String]
  def blobs(size: Int): RxStream[Blob]
  def anything(): RxStream[Any]
  def throwAt(n: Int): RxStream[Int]

case class Blob(name: String, data: Array[Byte])

class CountApiImpl extends CountApi:
  def countTo(n: Int): Rx[Int]   = Rx.fromSeq(1 to n)
  def failAfter(n: Int): Rx[Int] = Rx
    .fromSeq(1 to n)
    .concat(Rx.exception(ServiceStatus.INVALID_ARGUMENT_U2.newException("too far")))

  def answer(): Int = 42

  def anything(): RxStream[Any] = RxStream(Rx.single(Map("a" -> 1)))

  def throwAt(n: Int): RxStream[Int] = RxStream(
    Rx.fromSeq(1 to 3)
      .map { i =>
        if i == n then
          throw ServiceStatus.INVALID_ARGUMENT_U2.newException(s"bad ${i}")
        i
      }
  )

  def letters(word: String): RxStream[String] = RxStream(Rx.fromSeq(word.map(_.toString)))

  def blobs(size: Int): RxStream[Blob] = RxStream(
    Rx.fromSeq(1 to 2).map(i => Blob(s"b${i}", Array.tabulate(size)(j => (i * j).toByte)))
  )

/**
  * Serves streaming calls from an RPCDispatcher in memory: a streamed response becomes the bytes of
  * its body, as an HTTP server would write them. `transformBody` stands for the network.
  */
private class InMemoryStreamingChannelFactory(
    dispatcher: RPCDispatcher,
    transformBody: Rx[Array[Byte]] => Rx[Array[Byte]] = identity
) extends HttpChannelFactory:
  // The Content-Type of the last streamed response
  var lastContentType: Option[String] = None

  private def handle(request: Request): Response =
    var result: Response = null
    RxRunner.runOnce(dispatcher.dispatch(request)) {
      case OnNext(r: Response) =>
        result = r
      case _ =>
    }
    result

  override def newChannel: HttpChannel = throw NotImplementedError("async only")

  override def newAsyncChannel: HttpAsyncChannel =
    new HttpAsyncChannel:
      override def send(request: Request, config: HttpClientConfig): Rx[Response] = Rx.single(
        handle(request)
      )

      override def sendStreaming(request: Request, config: HttpClientConfig): Rx[Array[Byte]] =
        sendStreaming(request, config, _ => ())

      override def sendStreaming(
          request: Request,
          config: HttpClientConfig,
          onResponse: HttpResponse => Unit
      ): Rx[Array[Byte]] =
        val response = handle(request)
        onResponse(response.withContent(HttpContent.Empty))
        if !response.isSuccessful then
          Rx.exception(HttpException.fromResponse(response))
        else if response.isStreamed then
          lastContentType = response.contentType.map(_.value)
          transformBody(response.streamedBody)
        else
          Rx.single(response.content.toContentBytes)

end InMemoryStreamingChannelFactory

/** Answers every streaming call with `body`, as a server of any behavior could. */
private class FixedBodyChannelFactory(contentType: String, body: Rx[Array[Byte]])
    extends HttpChannelFactory:
  override def newChannel: HttpChannel = throw NotImplementedError("async only")

  override def newAsyncChannel: HttpAsyncChannel =
    new HttpAsyncChannel:
      override def send(request: Request, config: HttpClientConfig): Rx[Response] =
        throw NotImplementedError("streaming only")

      override def sendStreaming(request: Request, config: HttpClientConfig): Rx[Array[Byte]] = body

      override def sendStreaming(
          request: Request,
          config: HttpClientConfig,
          onResponse: HttpResponse => Unit
      ): Rx[Array[Byte]] =
        onResponse(Response.ok.withContentType(ContentType(contentType)))
        body

class RPCStreamTest extends UniTest:
  private val client =
    Http
      .client
      .withChannelFactory(
        InMemoryStreamingChannelFactory(RPCDispatcher(RPCRouter.of[CountApi](CountApiImpl())))
      )
      .newAsyncClient

  private val rpc = RPCClient.of[CountApi].newAsyncClient(client)

  /** The values and the failure of a stream that runs to its end synchronously. */
  private def collect[A](rx: Rx[A]): (Seq[A], Option[Throwable]) =
    val values    = Seq.newBuilder[A]
    var failure   = Option.empty[Throwable]
    var completed = false
    RxRunner.run(rx) {
      case OnNext(v) =>
        values += v.asInstanceOf[A]
      case OnFailure(e) =>
        failure = Some(e)
      case OnCompletion =>
        completed = true
    }
    (completed || failure.isDefined) shouldBe true
    (values.result(), failure)

  test("stream emits every value of the server's Rx") {
    collect(rpc.stream[Int]("countTo", 3)) shouldBe (Seq(1, 2, 3), None)
  }

  test("stream emits every value of a method returning RxStream") {
    collect(rpc.stream[String]("letters", "abc")) shouldBe (Seq("a", "b", "c"), None)
  }

  test("a unary call to the same method still gets the first value") {
    collect(rpc.call[Int]("countTo", 3)) shouldBe (Seq(1), None)
  }

  test("a method that returns a plain value streams it as one event") {
    collect(rpc.stream[Int]("answer")) shouldBe (Seq(42), None)
  }

  test("a failure while streaming ends the stream with the server's ServiceException") {
    val (values, failure) = collect(rpc.stream[Int]("failAfter", 2))
    values shouldBe Seq(1, 2)
    failure shouldMatch { case Some(e: ServiceException) =>
      e.status shouldBe ServiceStatus.INVALID_ARGUMENT_U2
      e.message shouldBe "too far"
    }
  }

  test("a server that answers without streaming fails the stream instead of completing it") {
    // A dispatcher that ignores Accept, as a server without streaming RPC does
    val unary =
      new RPCDispatcher(Seq(RPCRouter.of[CountApi](CountApiImpl()))):
        override def dispatch(request: Request): Rx[Response] = super.dispatch(
          request.withAccept("application/json")
        )
    val old = RPCClient
      .of[CountApi]
      .newAsyncClient(
        Http.client.withChannelFactory(InMemoryStreamingChannelFactory(unary)).newAsyncClient
      )
    val (values, failure) = collect(old.stream[Int]("countTo", 3))
    values shouldBe Seq.empty
    failure shouldMatch { case Some(e: ServiceException) =>
      e.status shouldBe ServiceStatus.UNIMPLEMENTED_U8
    }
  }

  private val dispatcher = RPCDispatcher(RPCRouter.of[CountApi](CountApiImpl()))

  private def clientOf(
      factory: HttpChannelFactory,
      config: HttpClientConfig => HttpClientConfig = identity
  ): RPCAsyncClient = RPCClient
    .of[CountApi]
    .newAsyncClient(config(Http.client.withChannelFactory(factory)).newAsyncClient)

  /** A dispatcher that sees only the first media type, as one without binary frames does */
  private def sseOnly: RPCDispatcher =
    new RPCDispatcher(Seq(RPCRouter.of[CountApi](CountApiImpl()))):
      override def dispatch(request: Request): Rx[Response] =
        val accept = request.header(HttpHeader.Accept).getOrElse("")
        super.dispatch(request.withAccept(accept.takeWhile(_ != ',')))

  test("both formats carry the same values and failures") {
    val binary = InMemoryStreamingChannelFactory(dispatcher)
    val sse    = InMemoryStreamingChannelFactory(sseOnly)
    for (factory, contentType) <- Seq(
        binary -> "application/x-uni-rpc-stream",
        sse    -> "text/event-stream"
      )
    do
      val rpc = clientOf(factory)
      collect(rpc.stream[Int]("countTo", 3)) shouldBe (Seq(1, 2, 3), None)
      factory.lastContentType shouldBe Some(contentType)
      collect(rpc.stream[Int]("countTo", 0)) shouldBe (Seq.empty, None)
      val (blobs, blobFailure) = collect(rpc.stream[Blob]("blobs", 1000))
      blobFailure shouldBe None
      blobs.map(_.name) shouldBe Seq("b1", "b2")
      blobs(1).data.toSeq shouldBe Seq.tabulate(1000)(j => (2 * j).toByte)
      val (values, failure) = collect(rpc.stream[Int]("failAfter", 2))
      values shouldBe Seq(1, 2)
      failure shouldMatch { case Some(e: ServiceException) =>
        e.message shouldBe "too far"
      }
  }

  test("a request filter can keep streams on SSE") {
    val factory = InMemoryStreamingChannelFactory(dispatcher)
    val rpc     = clientOf(
      factory,
      _.withRequestFilter { r =>
        if RPCDispatcher.acceptsBinaryStream(r) then
          r.withAcceptEventStream
        else
          r
      }
    )
    collect(rpc.stream[Int]("countTo", 2)) shouldBe (Seq(1, 2), None)
    factory.lastContentType shouldBe Some("text/event-stream")
  }

  test("binary frames carry a value that is too large for SSE") {
    val (values, failure) = collect(rpc.stream[Blob]("blobs", 1000000))
    failure shouldBe None
    values.map(_.data.length) shouldBe Seq(1000000, 1000000)
  }

  test("refuse a value over maxStreamValueBytes") {
    val rpc = clientOf(InMemoryStreamingChannelFactory(dispatcher), _.withMaxStreamValueBytes(500))
    val (values, failure) = collect(rpc.stream[Blob]("blobs", 1000))
    values shouldBe Seq.empty
    failure shouldMatch { case Some(e: HttpException) =>
      e.getMessage shouldContain "over the limit of 500 bytes"
    }
  }

  test("a stream that is cut fails with HttpException after its values") {
    // A body that ends normally, but without the end frame
    val silent = InMemoryStreamingChannelFactory(dispatcher, _.take(2))
    // A connection error in the middle of the body
    val broken = InMemoryStreamingChannelFactory(
      dispatcher,
      _.take(2).concat(Rx.exception(java.io.IOException("reset")))
    )
    for factory <- Seq(silent, broken) do
      val (values, failure) = collect(clientOf(factory).stream[Int]("countTo", 3))
      values shouldBe Seq(1, 2)
      failure shouldMatch { case Some(e: HttpException) =>
        e.errorCode shouldBe HttpErrorCode.ConnectionFailed
      }
  }

  test("a failure is reported once") {
    val broken = InMemoryStreamingChannelFactory(
      dispatcher,
      _.take(1).concat(Rx.exception(java.io.IOException("reset")))
    )
    collect(
      clientOf(broken)
        .stream[Int]("countTo", 3)
        .recover { case _: HttpException =>
          -1
        }
    ) shouldBe (Seq(1, -1), None)
    val (values, _) = collect(
      rpc
        .stream[Int]("failAfter", 1)
        .recover { case _ =>
          -1
        }
    )
    values shouldBe Seq(1, -1)
  }

  private val binaryType = "application/x-uni-rpc-stream"

  private def fixed(contentType: String, body: Rx[Array[Byte]]): RPCAsyncClient = clientOf(
    FixedBodyChannelFactory(contentType, body)
  )

  test("nothing follows the error of a method whose operator throws") {
    for accept <- Seq(s"text/event-stream, ${binaryType}", "text/event-stream") do
      val req = Request
        .post(s"/${RPCClient.of[CountApi].serviceName}/throwAt")
        .withJsonContent("""{"request":{"n":2}}""")
        .withAccept(accept)
      val (responses, _) = collect(dispatcher.dispatch(req))
      // The first value, then the error
      val (chunks, failure) = collect(responses.head.streamedBody)
      failure shouldBe None
      chunks.size shouldBe 2
      String(chunks.last, "UTF-8") shouldContain "bad 2"
  }

  test("refuse a value that nests too deeply for the stack") {
    val nested            = Array.fill(200000)(0x91.toByte) :+ 0xc0.toByte
    val header            = Array[Byte](1, 0, 0x03, 0x0d, 0x41)
    val (values, failure) = collect(
      fixed(binaryType, Rx.single(header ++ nested)).stream[Any]("anything")
    )
    values shouldBe Seq.empty
    failure.map(_.getMessage).getOrElse("") shouldContain "nest deeper than 512"
  }

  test("a connection error after the end frame is not a cut") {
    val whole =
      RPCFrame.encodeValue(
        wvlet.uni.weaver.Weaver.intWeaver.asInstanceOf[wvlet.uni.weaver.Weaver[Any]],
        7
      ) ++ RPCFrame.encodeEnd
    val body = Rx.single(whole).concat(Rx.exception(java.io.IOException("reset")))
    collect(fixed(binaryType, body).stream[Int]("answer")) shouldBe (Seq(7), None)
  }

  test("an answer without streaming fails at its first bytes") {
    var read = 0
    val body = Rx.fromIterator(
      Iterator
        .from(0)
        .take(1000)
        .map { _ =>
          read += 1
          Array[Byte](1)
        }
    )
    val (_, failure) = collect(fixed("application/json", body).stream[Int]("answer"))
    failure shouldMatch { case Some(e: ServiceException) =>
      e.status shouldBe ServiceStatus.UNIMPLEMENTED_U8
    }
    read shouldBe 1
    collect(fixed("application/json", Rx.empty).stream[Int]("answer"))._2.isDefined shouldBe true
  }

  test("a byte stream of SSE text is a byte stream, not a stream of events") {
    val r = Response.byteStream(Rx.empty, ContentType.TextEventStream)
    r.isByteStream shouldBe true
    r.isEventStream shouldBe false
  }

  test("acceptsBinaryStream needs both types, SSE first") {
    val req                              = Request.post("/CountApi/countTo")
    def accepts(accept: String): Boolean = RPCDispatcher.acceptsBinaryStream(req.withAccept(accept))
    RPCDispatcher.acceptsBinaryStream(req) shouldBe false
    accepts("text/event-stream, application/x-uni-rpc-stream") shouldBe true
    accepts("text/event-stream;q=1, */*, Application/X-Uni-RPC-Stream;q=0.5") shouldBe true
    accepts("text/event-stream") shouldBe false
    accepts("application/x-uni-rpc-stream") shouldBe false
    accepts("application/json, text/event-stream, application/x-uni-rpc-stream") shouldBe false
  }

  test("acceptsEventStream reads the Accept header") {
    val req = Request.post("/CountApi/countTo")
    RPCDispatcher.acceptsEventStream(req) shouldBe false
    RPCDispatcher.acceptsEventStream(req.withAcceptEventStream) shouldBe true
    RPCDispatcher.acceptsEventStream(
      req.withAccept("text/event-stream; charset=utf-8, */*")
    ) shouldBe true
    // Listed after JSON: a unary client that also accepts SSE keeps its JSON answer
    RPCDispatcher.acceptsEventStream(req.withAccept("application/json, text/event-stream")) shouldBe
      false
    RPCDispatcher.acceptsEventStream(req.withAccept("application/json")) shouldBe false
  }

end RPCStreamTest
