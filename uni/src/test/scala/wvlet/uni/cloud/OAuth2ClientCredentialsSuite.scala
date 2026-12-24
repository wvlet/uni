package wvlet.uni.cloud

import wvlet.uni.auth.AuthHttp
import wvlet.uni.http.Http
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.http.ServerSentEvent
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import java.util.concurrent.atomic.AtomicInteger

/**
  * The limits of the catalog token request against an in-process server. Runs on the JVM and Scala
  * Native. The sync client of Node.js blocks the thread that would serve the answer.
  */
abstract class OAuth2ClientCredentialsSuite extends UniTest:

  private val chunkSize = 64 * 1024
  private val chunks    = 1024

  private def withServer[A](handler: Request => Response)(body: String => A): Rx[A] = Http
    .server
    .withPort(0)
    .withHandler(handler)
    .startAndAwait(server => Rx.single(body(s"http://localhost:${server.localPort}/token")))

  private def withToken[A](uri: String, http: HttpClientConfig = Http.client)(
      body: OAuth2ClientCredentials => A
  ): A =
    val oauth = OAuth2ClientCredentials(
      uri,
      "id",
      "secret",
      "all",
      basicAuth = false,
      http,
      () => 0L
    )
    try body(oauth)
    finally oauth.close()

  private def failure(uri: String): CloudException =
    withToken(uri)(oauth => intercept[CloudException](oauth.token))

  private def tokenOfSize(size: Int): Response =
    val head = """{"access_token":"t","pad":""""
    Response.ok.withJsonContent(s"""${head}${"x" * (size - head.length - 2)}"}""")

  test("read a token and the error code of an error answer") {
    withServer(req =>
      if req.query.toSeq.isEmpty then
        Response.ok.withJsonContent("""{"access_token":"t","expires_in":3600}""")
      else
        Response(HttpStatus.BadRequest_400).withJsonContent("""{"error":"invalid_client"}""")
    ) { uri =>
      withToken(uri)(_.token) shouldBe "t"
      val e = failure(s"${uri}?a=1")
      e.code shouldBe CloudErrorCode.InvalidCredentials
      e.getMessage shouldContain "HTTP 400: invalid_client"
    }
  }

  test("accept an answer of the largest size and refuse one more byte") {
    withServer(req => tokenOfSize(AuthHttp.MaxBodyBytes + req.query.toSeq.size)) { uri =>
      withToken(uri)(_.token) shouldBe "t"
      val e = failure(s"${uri}?a=1")
      e.code shouldBe CloudErrorCode.InvalidResponse
      e.getMessage shouldContain "larger than"
    }
  }

  for (status, message) <- Seq(
      HttpStatus.Ok_200                  -> "larger than",
      HttpStatus.BadRequest_400          -> "HTTP 400",
      HttpStatus.InternalServerError_500 -> "HTTP 500"
    )
  do
    test(s"stop the download of an oversized HTTP ${status.code} answer") {
      val sent = AtomicInteger(0)
      val data = "x" * chunkSize
      withServer(_ =>
        Response
          .eventStream(
            Rx.fromSeq(0 until chunks)
              .map { _ =>
                sent.incrementAndGet()
                ServerSentEvent.data(data)
              }
          )
          .withStatus(status)
      ) { uri =>
        failure(uri).getMessage shouldContain message
        debug(s"sent ${sent.get()} of ${chunks} chunks")
        (sent.get() > 0) shouldBe true
        (sent.get() < chunks) shouldBe true
      }
    }

  for (body, events) <- Seq[(String, () => Rx[ServerSentEvent])](
      "never ends" -> { () =>
        val events = Rx.queue[ServerSentEvent]()
        events.put(ServerSentEvent.data("x"))
        events
      },
      "keeps coming slowly" -> { () =>
        Rx.intervalMillis(50).map(i => ServerSentEvent.data(s"${i}"))
      }
    )
  do
    test(s"time out when the body ${body}") {
      withServer(_ => Response.eventStream(events())) { uri =>
        withToken(uri, Http.client.withReadTimeoutMillis(300)) { oauth =>
          val start         = System.nanoTime()
          val e             = intercept[Exception](oauth.token)
          val elapsedMillis = (System.nanoTime() - start) / 1000000
          debug(s"${e} after ${elapsedMillis} ms")
          // Not an unrelated failure
          (elapsedMillis >= 250) shouldBe true
          (elapsedMillis < 10000) shouldBe true
        }
      }
    }

  test("other requests read a larger body than maxResponseBytes") {
    withServer(_ => Response.ok.withTextContent("x" * 5000)) { uri =>
      val client = Http.client.withMaxResponseBytes(1000).newSyncClient
      try
        client.send(Request.get(uri)).content.length shouldBe 5000
        client.sendCapped(Request.get(uri)).content.length shouldBe 1001
      finally
        client.close()
    }
  }

end OAuth2ClientCredentialsSuite
