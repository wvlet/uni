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

import java.io.{BufferedReader, InputStreamReader}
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

  private def withFeed[A](feed: Feed)(body: HttpServer => A): A =
    withStream(Rx.fromResource(feed)(_.values))(body)

  protected def withStream[A](values: Rx[String])(body: HttpServer => A): A =
    val server = startServer(_ =>
      Rx.single(Response.eventStream(values.map(ServerSentEvent.data(_))))
    )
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

  test("hold the source back while the client doesn't read") {
    val feed = Feed(Total)
    withFeed(feed) { server =>
      val socket = openStream(server)
      try
        val paused = feed.awaitPause()
        debug(s"The source paused after ${paused} of ${Total} values")
        (paused < Total / 2) shouldBe true
        feed.closed.getCount shouldBe 1L

        // Every value arrives, in order, once the client reads
        val in   = BufferedReader(InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8))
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

  test("end an endless source when the client disconnects") {
    val feed = Feed()
    withFeed(feed) { server =>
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

  test("end an endless source when the server stops") {
    val feed = Feed()
    withFeed(feed) { server =>
      val socket = openStream(server)
      try
        feed.awaitPause()
        server.stop()
        feed.awaitClosed() shouldBe true
      finally
        socket.close()
    }
  }

end StreamBackpressureSpec
