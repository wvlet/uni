package wvlet.uni.http

import wvlet.uni.http.rpc.{RPCClient, RPCHandler, RPCRouter}
import wvlet.uni.rx.*
import wvlet.uni.test.UniTest

import scala.concurrent.{Future, Promise}
import scala.scalajs.js

/**
  * A slow or gone client holds back or ends the source of a streamed response on Node.js, as
  * `StreamBackpressureSpec` checks for the other servers.
  */
class NodeStreamBackpressureTest extends UniTest:
  import NodeStreamBackpressureTest.*

  private given scala.concurrent.ExecutionContext =
    scala.scalajs.concurrent.JSExecutionContext.queue

  // 32 MB in total: far more than the buffers of both ends hold
  private val Total = 2000

  private val formats: Seq[(String, Rx[String] => Response)] = Seq(
    "events" -> (values => Response.eventStream(values.map(ServerSentEvent.data(_)))),
    "bytes" -> (values => Response.byteStream(values.map(v => s"data: ${v}\n\n".getBytes("UTF-8"))))
  )

  private def index(value: String): Int = value.takeWhile(_ != ' ').toInt

  private def withServer(handler: RxHttpHandler)(body: HttpServer => Future[Any]): Rx[Any] =
    NodeServerConfig()
      .withRxHandler(handler)
      .withPort(0)
      .startAndAwait(server => Rx.future(body(server)).timeout(30000))

  private def sleep(millis: Int): Future[Unit] =
    val p = Promise[Unit]()
    js.timers.setTimeout(millis)(p.success(()))
    p.future

  /** A client that reads nothing until `readAll` */
  private class SlowClient(server: HttpServer):
    private val socket = NodeModules.builtin("net").connect(server.localPort, "127.0.0.1")
    private var text   = ""
    private val ended  = Promise[String]()
    socket.pause()
    socket.on("error", ((_: js.Any) => ()): js.Function1[js.Any, Unit])
    socket.write("GET /events HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")

    def readAll(): Future[String] =
      val chunks                             = js.Array[js.Any]()
      val onData: js.Function1[js.Any, Unit] = c => chunks.push(c)
      val onEnd: js.Function0[Unit]          =
        () =>
          ended.trySuccess(
            js.Dynamic.global.Buffer.concat(chunks).applyDynamic("toString")("utf8").toString
          )
      socket.on("data", onData)
      socket.on("end", onEnd)
      socket.resume()
      ended.future

    def close(): Unit = socket.destroy()

  end SlowClient

  for (name, format) <- formats do
    test(s"hold the source back while the client doesn't read (${name})") {
      val feed = Feed(Total)
      withServer(_ => Rx.single(format(Rx.fromResource(feed)(_.values)))) { server =>
        val client = SlowClient(server)
        for
          paused <- feed.awaitPause()
          _ = debug(s"The source paused after ${paused} of ${Total} values")
          _ = (paused < Total / 2) shouldBe true
          _ = feed.closed.isCompleted shouldBe false
          text <- client.readAll()
          _    <- feed.closed.future
        yield text
          .linesIterator
          .filter(_.startsWith("data: "))
          .map(l => index(l.stripPrefix("data: ")))
          .toSeq shouldBe (0 until Total)
      }
    }

    test(s"end an endless source when the client disconnects (${name})") {
      val feed = Feed()
      withServer(_ => Rx.single(format(Rx.fromResource(feed)(_.values)))) { server =>
        val client = SlowClient(server)
        for
          _ <- feed.awaitPause()
          _ = feed.closed.isCompleted shouldBe false
          _ = client.close()
          _ <- feed.closed.future
        yield ()
      }
    }

  end for

  test("close a paused source when another source of the response fails") {
    val feed   = Feed()
    val broken = Promise[String]()
    val body   = Rx.fromResource(feed)(_.values).merge(Rx.future(broken.future))
    withServer(_ => Rx.single(formats.head._2(body))) { server =>
      val client = SlowClient(server)
      for
        _ <- feed.awaitPause()
        _ = broken.failure(IllegalStateException("broken source"))
        _ <- feed.closed.future
      yield client.close()
    }
  }

  test("open no source for a client that left before the response") {
    val feed     = Feed()
    var opened   = 0
    val received = Promise[Unit]()
    val answer   = Promise[Unit]()
    val body     = Rx
      .single {
        opened += 1
        ()
      }
      .flatMap(_ => Rx.fromResource(feed)(_.values))
    val handler = RxHttpHandler { _ =>
      received.success(())
      Rx.future(answer.future.map(_ => formats.head._2(body)))
    }
    withServer(handler) { server =>
      val client = SlowClient(server)
      for
        _ <- received.future
        _ = client.close()
        _ <- sleep(200)
        _ = answer.success(())
        _ <- sleep(200)
      yield opened shouldBe 0
    }
  }

  test("end the server's source when the subscriber stops without a cancel") {
    val feed = Feed()
    withServer(_ => Rx.single(formats.head._2(Rx.fromResource(feed)(_.values)))) { server =>
      val http   = Http.client.withBaseUri(s"http://127.0.0.1:${server.localPort}").newAsyncClient
      val failed = Promise[Unit]()
      RxRunner.run(
        http.sendStreaming(Request.get("/")).map[Int](_ => throw IllegalStateException("bad chunk"))
      ) {
        case OnError(_) | OnFailure(_) =>
          failed.trySuccess(())
        case _ =>
      }
      for
        _ <- failed.future
        _ <- feed.closed.future
      yield ()
    }
  }

  test("hold back a producer that offers to an RxBoundedQueue") {
    val feed            = Feed(Total)
    val queue           = RxBoundedQueue[String](4)
    val values          = feed.values
    def produce(): Unit =
      if values.hasNext then
        RxRunner.run(queue.offer(values.next())) {
          case OnNext(_) =>
            js.timers.setTimeout(0)(produce())
          case _ =>
        }
    withServer(_ => Rx.single(formats.head._2(queue))) { server =>
      val client = SlowClient(server)
      produce()
      for paused <- feed.awaitPause()
      yield
        client.close()
        (paused < Total / 2) shouldBe true
    }
  }

  test("hold a streaming RPC method back while parFlatMap is busy") {
    val feed = Feed(Total)
    withServer(RPCHandler(RPCRouter.of[FeedApi](FeedApiImpl(feed)))) { server =>
      val http   = Http.client.withBaseUri(s"http://127.0.0.1:${server.localPort}").newAsyncClient
      val resume = Promise[Unit]()
      val done   = Promise[Unit]()
      val seen   = Seq.newBuilder[Int]
      RxRunner.run(
        RPCClient
          .of[FeedApi]
          .newAsyncClient(http)
          .stream[String]("read")
          .parFlatMap(1)(v => Rx.future(resume.future.map(_ => index(v))))
      ) {
        case OnNext(i) =>
          seen += i.asInstanceOf[Int]
        case OnFailure(e) =>
          done.tryFailure(e)
        case OnCompletion =>
          done.trySuccess(())
        case _ =>
      }
      for
        paused <- feed.awaitPause()
        _ = debug(s"The method paused after ${paused} of ${Total} values")
        _ = (paused < Total / 2) shouldBe true
        _ = resume.success(())
        _ <- done.future
        _ <- feed.closed.future
      yield seen.result() shouldBe (0 until Total)
    }
  }

end NodeStreamBackpressureTest

object NodeStreamBackpressureTest:
  private val Padding = "x" * (16 * 1024)

  /** Counts the values taken from it, and tells when it is closed */
  class Feed(count: Int = Int.MaxValue) extends AutoCloseable:
    var produced                 = 0
    val closed                   = Promise[Unit]()
    def values: Iterator[String] = Iterator
      .from(0)
      .takeWhile(_ < count)
      .map { i =>
        produced += 1
        s"${i} ${Padding}"
      }

    override def close(): Unit = closed.success(())

    /** Wait until no value was taken for a while, and return how many were */
    def awaitPause(): Future[Int] =
      val result                             = Promise[Int]()
      def check(last: Int, quiet: Int): Unit =
        js.timers
          .setTimeout(50) {
            if produced == 0 || produced != last then
              check(produced, 0)
            else if quiet < 5 then
              check(last, quiet + 1)
            else
              result.success(produced)
          }
      check(-1, 0)
      result.future

  end Feed

  trait FeedApi:
    def read(): RxStream[String]

  class FeedApiImpl(feed: Feed) extends FeedApi:
    def read(): RxStream[String] = RxStream(Rx.fromResource(feed)(_.values))

end NodeStreamBackpressureTest
