package wvlet.uni.http

import wvlet.uni.rx.OnNext
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxEvent
import wvlet.uni.rx.RxRunner
import wvlet.uni.test.UniTest

/**
  * A one-value stream whose handler throws sends OnError, then OnCompletion. A reporter of the end
  * must report only the error.
  */
class StreamEndReportTest extends UniTest:

  private def runWithThrowingHandler(rx: Rx[Any]): Seq[RxEvent] =
    val seen = Seq.newBuilder[RxEvent]
    RxRunner.runContinuously(rx) { ev =>
      seen += ev
      ev match
        case OnNext(_) =>
          throw IllegalStateException("bad")
        case _ =>
    }
    seen.result()

  test("the access log writes one entry") {
    val w      = HttpAccessLogWriter.inMemory()
    val stream = HttpAccessLogWriter.inMemory()
    val filter = HttpAccessLogFilter(w, HttpAccessLogConfig().withStreamWriter(stream))
    val events = Rx.single(ServerSentEvent(data = "a"))
    val rx     = filter.apply(Request.get("/events"), _ => Rx.single(Response.eventStream(events)))
    var response = Option.empty[Response]
    RxRunner.run(rx) {
      case OnNext(r: Response) =>
        response = Some(r)
      case _ =>
    }
    runWithThrowingHandler(response.get.events)
    stream.entries.map(_.get("exception_message")) shouldBe Seq(Some("bad"))
  }

  test("the SSE handler receives onError only") {
    val channel =
      new HttpAsyncChannel:
        override def send(request: HttpRequest, config: HttpClientConfig): Rx[HttpResponse] =
          Rx.empty
        override def sendStreaming(
            request: HttpRequest,
            config: HttpClientConfig
        ): Rx[Array[Byte]] = Rx.single("data: a\n\n".getBytes("UTF-8"))
        override def sendStreaming(
            request: HttpRequest,
            config: HttpClientConfig,
            onResponse: HttpResponse => Unit
        ): Rx[Array[Byte]] = Rx
          .single(())
          .flatMap { _ =>
            onResponse(HttpResponse(HttpStatus.Ok_200))
            sendStreaming(request, config)
          }

        override def close(): Unit = ()
    val calls   = Seq.newBuilder[String]
    val handler =
      new ServerSentEventHandler:
        override def onEvent(e: ServerSentEvent): Unit = calls += "event"
        override def onError(e: Throwable): Unit       = calls += "error"
        override def onCompletion(): Unit              = calls += "completion"
    val client = DefaultHttpAsyncClient(HttpClientConfig(), channel)
    val stream = client.sendSSE(Request.get("http://x/").withEventHandler(handler))
    runWithThrowingHandler(stream)
    calls.result() shouldBe Seq("event", "error")
    // Another run of the same stream starts over
    RxRunner.runContinuously(stream)(_ => ())
    calls.result() shouldBe Seq("event", "error", "event", "completion")
  }

end StreamEndReportTest
