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

import wvlet.uni.http.rpc.{RPCClient, RPCHandler, RPCRouter}
import wvlet.uni.rx.{
  OnCompletion,
  OnFailure,
  OnNext,
  Rx,
  RxBoundedQueue,
  RxRunner,
  RxStream,
  evalOnBlocking
}
import wvlet.uni.test.UniTest

import java.io.{BufferedReader, ByteArrayOutputStream, InputStreamReader}
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}

object StreamBackpressureSpec:
  /** Counts the values taken from it, and tells when it is closed */
  class Feed(count: Int = Int.MaxValue) extends AutoCloseable:
    val produced                 = AtomicInteger(0)
    val closed                   = CountDownLatch(1)
    def values: Iterator[String] = Iterator
      .from(0)
      .takeWhile(_ < count)
      .map { i =>
        produced.incrementAndGet()
        s"${i} ${Padding}"
      }

    override def close(): Unit = closed.countDown()

    def awaitClosed(): Boolean = closed.await(10, TimeUnit.SECONDS)

    /** Wait until no value was taken for a while, and return how many were */
    def awaitPause(): Int =
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
      var last     = -1
      var quiet    = 0
      while quiet < 5 && System.nanoTime() < deadline do
        Thread.sleep(100)
        val n = produced.get()
        if n > 0 && n == last then
          quiet += 1
        else
          quiet = 0
        last = n
      last

  end Feed

  private val Padding = "x" * (16 * 1024)

  trait FeedApi:
    def read(): RxStream[String]

  class FeedApiImpl(feed: Feed) extends FeedApi:
    def read(): RxStream[String] = RxStream(Rx.fromResource(feed)(_.values))

end StreamBackpressureSpec

/**
  * A slow or gone client holds back or ends the source of a streamed response, on one server
  * backend. A subclass starts the backend's server.
  */
abstract class StreamBackpressureSpec extends UniTest:
  import StreamBackpressureSpec.*

  /** Start this backend's server on an ephemeral port with `handler`. */
  protected def startServer(handler: RxHttpHandler): HttpServer

  // 32 MB in total: far more than the socket buffers of both ends hold
  private val Total = 2000

  // Both kinds of streamed response share the write path. The byte stream sends the same text
  private val formats: Seq[(String, Rx[String] => Response)] = Seq(
    "events" -> (values => Response.eventStream(values.map(ServerSentEvent.data(_)))),
    "bytes"  -> (
      values =>
        Response.byteStream(
          values.map(v => s"data: ${v}\n\n".getBytes(StandardCharsets.UTF_8)),
          ContentType.TextPlain
        )
    )
  )

  private def withFeed[A](feed: Feed, format: Rx[String] => Response)(body: HttpServer => A): A =
    withStream(Rx.fromResource(feed)(_.values), format)(body)

  protected def withStream[A](values: Rx[String], format: Rx[String] => Response = formats.head._2)(
      body: HttpServer => A
  ): A =
    val server = startServer(_ => Rx.single(format(values)))
    try body(server)
    finally server.stop()

  protected def openStream(server: HttpServer): Socket =
    val socket = Socket()
    socket.setReceiveBufferSize(64 * 1024)
    socket.setSoTimeout(20000)
    socket.connect(InetSocketAddress("127.0.0.1", server.localPort))
    socket
      .getOutputStream
      .write("GET /events HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.UTF_8))
    socket.getOutputStream.flush()
    socket

  private def index(value: String): Int = value.takeWhile(_ != ' ').toInt

  for (name, format) <- formats do
    test(s"hold the source back while the client doesn't read (${name})") {
      val feed = Feed(Total)
      withFeed(feed, format) { server =>
        val socket = openStream(server)
        try
          val paused = feed.awaitPause()
          debug(s"The source paused after ${paused} of ${Total} values")
          (paused < Total / 2) shouldBe true
          feed.closed.getCount shouldBe 1L

          // Every value arrives, in order, once the client reads
          val in = BufferedReader(InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8))
          val seen = Vector.newBuilder[Int]
          var n    = 0
          while n < Total do
            val line = in.readLine()
            if line == null then
              fail(s"The stream ended after ${n} values")
            if line.startsWith("data: ") then
              seen += index(line.stripPrefix("data: "))
              n += 1
          seen.result() shouldBe (0 until Total).toVector
          feed.awaitClosed() shouldBe true
        finally
          socket.close()
      }
    }

  test("hold back a source that starts on another thread") {
    val feed = Feed(Total)
    withStream(Rx.single(()).evalOnBlocking.flatMap(_ => Rx.fromResource(feed)(_.values))) {
      server =>
        val socket = openStream(server)
        try (feed.awaitPause() < Total / 2) shouldBe true
        finally socket.close()
        feed.awaitClosed() shouldBe true
    }
  }

  test("hold back a producer that offers to an RxBoundedQueue") {
    val feed     = Feed(Total)
    val queue    = RxBoundedQueue[String](4)
    val producer = Thread(() => feed.values.foreach(v => queue.offer(v).await))
    producer.setDaemon(true)
    withStream(queue) { server =>
      val socket = openStream(server)
      try
        // The response head shows that the stream is being served
        (socket.getInputStream.read() >= 0) shouldBe true
        producer.start()
        (feed.awaitPause() < Total / 2) shouldBe true
      finally
        socket.close()
    }
  }

  test("hold a streaming RPC method back while the subscriber is busy") {
    val feed   = Feed(Total)
    val server = startServer(RPCHandler(RPCRouter.of[FeedApi](FeedApiImpl(feed))))
    val http   = Http.client.withBaseUri(s"http://127.0.0.1:${server.localPort}").newAsyncClient
    try
      val resume = CountDownLatch(1)
      val done   = CountDownLatch(1)
      val seen   = Vector.newBuilder[Int]
      val error  = AtomicReference[Throwable]()
      // On its own thread: values that arrived already are delivered to the subscribing thread
      val subscriber = Thread { () =>
        RxRunner.run(RPCClient.of[FeedApi].newAsyncClient(http).stream[String]("read")) {
          case OnNext(v) =>
            resume.await(30, TimeUnit.SECONDS)
            seen += index(v.asInstanceOf[String])
          case OnFailure(e) =>
            error.set(e)
            done.countDown()
          case OnCompletion =>
            done.countDown()
        }: Unit
      }
      subscriber.setDaemon(true)
      subscriber.start()
      val paused = feed.awaitPause()
      debug(s"The method paused after ${paused} of ${Total} values")
      (paused < Total / 2) shouldBe true
      resume.countDown()
      done.await(60, TimeUnit.SECONDS) shouldBe true
      error.get() shouldBe null
      seen.result() shouldBe (0 until Total).toVector
      feed.awaitClosed() shouldBe true
    finally
      http.close()
      server.stop()
    end try
  }

  test("close the source of a streaming method after a unary call") {
    val feed   = Feed()
    val server = startServer(RPCHandler(RPCRouter.of[FeedApi](FeedApiImpl(feed))))
    val http   = Http.client.withBaseUri(s"http://127.0.0.1:${server.localPort}").newSyncClient
    try
      index(RPCClient.of[FeedApi].newSyncClient(http).call[String]("read")) shouldBe 0
      feed.awaitClosed() shouldBe true
      feed.produced.get() shouldBe 1
    finally
      http.close()
      server.stop()
  }

  for (name, format) <- formats do
    test(s"end an endless source when the client disconnects (${name})") {
      val feed = Feed()
      withFeed(feed, format) { server =>
        val socket = openStream(server)
        try
          (socket.getInputStream.read() >= 0) shouldBe true
          feed.awaitPause()
          feed.closed.getCount shouldBe 1L
        finally
          socket.close()
        feed.awaitClosed() shouldBe true
      }
    }

  for (name, format) <- formats do
    test(s"end an endless source when the server stops (${name})") {
      val feed = Feed()
      withFeed(feed, format) { server =>
        val socket = openStream(server)
        try
          feed.awaitPause()
          server.stop()
          feed.awaitClosed() shouldBe true
        finally
          socket.close()
      }
    }

  test("stream bytes with their content type and headers, unchanged") {
    val chunks = Seq.tabulate(50)(i => Array.tabulate(i * 997)(j => (i + j).toByte))
    withResponse(
      Response
        .byteStream(Rx.fromSeq(chunks), ContentType("application/x-test"))
        .addHeader("X-Test", "1")
    ) { http =>
      val head = AtomicReference[HttpResponse]()
      val out  = ByteArrayOutputStream()
      endOf(http.sendStreaming(Request.get("/"), head.set(_)).tap(b => out.write(b))) shouldBe None
      out.toByteArray.toSeq shouldBe chunks.flatten
      head.get().contentType.map(_.fullType) shouldBe Some("application/x-test")
      head.get().header("X-Test") shouldBe Some("1")
      head.get().header(HttpHeader.CacheControl) shouldBe Some("no-cache")
    }
  }

  test("cut the body of a byte stream that fails") {
    val broken = Rx
      .single("first".getBytes(StandardCharsets.UTF_8))
      .concat(Rx.exception(IllegalStateException("broken source")))
    withResponse(Response.byteStream(broken)) { http =>
      val out = ByteArrayOutputStream()
      endOf(http.sendStreaming(Request.get("/")).tap(b => out.write(b))).isDefined shouldBe true
      out.toString("UTF-8") shouldBe "first"
    }
  }

  test("close the source of a streaming method when a value is over the client's limit") {
    val feed   = Feed()
    val server = startServer(RPCHandler(RPCRouter.of[FeedApi](FeedApiImpl(feed))))
    val http   =
      Http
        .client
        .withBaseUri(s"http://127.0.0.1:${server.localPort}")
        .withMaxStreamValueBytes(1024)
        .newAsyncClient
    try
      endOf(RPCClient.of[FeedApi].newAsyncClient(http).stream[String]("read")) shouldMatch {
        case Some(e: HttpException) =>
          e.getMessage shouldContain "over the limit of 1024 bytes"
      }
      feed.awaitClosed() shouldBe true
    finally
      http.close()
      server.stop()
  }

  test("close an SSE source when the client refuses a line over its limit") {
    val feed = Feed()
    val line = "x" * (ServerSentEventParser.DefaultMaxLineLength + 1)
    withStream(
      Rx.fromResource(feed)(f => Iterator.single("first") ++ Iterator.single(line) ++ f.values)
    ) { server =>
      val http = Http.client.withBaseUri(s"http://127.0.0.1:${server.localPort}").newAsyncClient
      try
        val seen = AtomicInteger(0)
        endOf(http.sendSSE(Request.get("/")).tap(_ => seen.incrementAndGet())) shouldMatch {
          case Some(_: ServerSentEventParser.EventTooLargeException) =>
        }
        seen.get() shouldBe 1
        feed.awaitClosed() shouldBe true
      finally
        http.close()
    }
  }

  private def withResponse[A](response: Response)(body: HttpAsyncClient => A): A =
    val server = startServer(_ => Rx.single(response))
    val http   = Http.client.withBaseUri(s"http://127.0.0.1:${server.localPort}").newAsyncClient
    try
      body(http)
    finally
      http.close()
      server.stop()

  /** Run a stream to its end, and return its failure */
  private def endOf(rx: Rx[?]): Option[Throwable] =
    val done    = CountDownLatch(1)
    val failure = AtomicReference[Option[Throwable]](None)
    RxRunner.run(rx) {
      case OnFailure(e) =>
        failure.set(Some(e))
        done.countDown()
      case OnCompletion =>
        done.countDown()
      case _ =>
    }
    done.await(30, TimeUnit.SECONDS) shouldBe true
    failure.get()

end StreamBackpressureSpec
