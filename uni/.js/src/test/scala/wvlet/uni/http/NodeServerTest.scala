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
import wvlet.uni.test.UniTest

/**
  * Verifies the Node.js HTTP server backend against the cross-platform async (Fetch) client. Each
  * test starts a server on an ephemeral port, waits for the asynchronous bind via `startAndAwait`,
  * then exercises it with `Http.client.newAsyncClient` (async only — the sync client would block
  * the single Node event loop and deadlock against an in-process server).
  */
class NodeServerTest extends UniTest:

  private given scala.concurrent.ExecutionContext =
    scala.scalajs.concurrent.JSExecutionContext.queue

  private def asyncClient(server: HttpServer): HttpAsyncClient =
    Http.client.withBaseUri(s"http://localhost:${server.localPort}").newAsyncClient

  test("should handle a GET request") {
    NodeServerConfig()
      .withHandler { request =>
        Response.ok(s"Hello from ${request.path}")
      }
      .withPort(0)
      .startAndAwait { server =>
        asyncClient(server)
          .send(Request.get("/test"))
          .map { response =>
            response.statusCode shouldBe 200
            response.contentAsString shouldBe Some("Hello from /test")
          }
      }
  }

  test("should handle a POST request with a body") {
    NodeServerConfig()
      .withHandler { request =>
        Response.ok(s"Received: ${request.content.toContentString}")
      }
      .withPort(0)
      .startAndAwait { server =>
        asyncClient(server)
          .send(Request.post("/data").withContent(HttpContent.text("payload")))
          .map { response =>
            response.statusCode shouldBe 200
            response.contentAsString shouldBe Some("Received: payload")
          }
      }
  }

  /** Send a request and return (status, body), including non-2xx responses. */
  private def statusAndBody(server: HttpServer, request: Request): Rx[(Int, Option[String])] =
    asyncClient(server)
      .noRetry
      .send(request)
      .map(r => (r.statusCode, r.contentAsString))
      .recover {
        case e: HttpMaxRetryException =>
          (e.statusCode, e.response.contentAsString)
        case e: HttpException =>
          (e.statusCode.getOrElse(-1), e.contentAsString)
      }

  test("should pass the shared limits to Node's createServer options") {
    val options = NodeHttpServer.serverOptions(
      NodeServerConfig()
        .withMaxHeaderSize(4096)
        .withRequestReadTimeoutMillis(20000)
        .withIdleTimeoutMillis(7000)
    )
    options.maxHeaderSize.asInstanceOf[Int] shouldBe 4096
    options.requestTimeout.asInstanceOf[Int] shouldBe 20000
    // Node rejects a headersTimeout above requestTimeout
    options.headersTimeout.asInstanceOf[Int] shouldBe 20000
    options.keepAliveTimeout.asInstanceOf[Int] shouldBe 7000
    NodeHttpServer
      .serverOptions(NodeServerConfig().noRequestReadTimeout)
      .headersTimeout
      .asInstanceOf[Int] shouldBe 0
    // Unset limits keep Node's defaults
    scala
      .scalajs
      .js
      .isUndefined(NodeHttpServer.serverOptions(NodeServerConfig()).requestTimeout) shouldBe true
  }

  test("should hand a streaming request its buffered body as a stream") {
    val config = NodeServerConfig()
      .withStreamingRequests(_.path == "/upload")
      .withHandler { request =>
        request.content match
          case s: HttpContent.StreamContent =>
            Response.ok(s"stream ${s.toContentString}")
          case other =>
            Response.ok(s"buffered ${other.toContentString}")
      }
      .withPort(0)
    config.startAndAwait { server =>
      for
        (_, streamed) <- statusAndBody(
          server,
          Request.post("/upload").withContent(HttpContent.text("abc"))
        )
        (_, buffered) <- statusAndBody(
          server,
          Request.post("/other").withContent(HttpContent.text("abc"))
        )
      yield
        streamed shouldBe Some("stream abc")
        buffered shouldBe Some("buffered abc")
    }
  }

  test("should reject request headers over maxHeaderSize with 431") {
    val config = NodeServerConfig()
      .withHandler(_ => Response.ok("ok"))
      .withMaxHeaderSize(1024)
      .withPort(0)
    config.startAndAwait { server =>
      for
        (okStatus, _) <- statusAndBody(server, Request.get("/"))
        (status, _)   <- statusAndBody(server, Request.get("/").addHeader("X-Big", "b" * 4000))
      yield
        okStatus shouldBe 200
        status shouldBe 431
    }
  }

  test("should reject a request body over maxContentLength with 413") {
    val config = NodeServerConfig()
      .withHandler { request =>
        Response.ok(s"Received: ${request.content.toContentString}")
      }
      .withMaxContentLength(16)
      .withPort(0)
    config.startAndAwait { server =>
      for
        (okStatus, okBody) <- statusAndBody(
          server,
          Request.post("/data").withContent(HttpContent.text("small"))
        )
        (status, _) <- statusAndBody(
          server,
          Request.post("/data").withContent(HttpContent.text("x" * 1024))
        )
      yield
        okStatus shouldBe 200
        okBody shouldBe Some("Received: small")
        status shouldBe 413
    }
  }

  test("should hide exception messages in 500 responses") {
    val config = NodeServerConfig()
      .withHandler { _ =>
        throw IllegalStateException("password=hunter2")
      }
      .withPort(0)
    config.startAndAwait { server =>
      statusAndBody(server, Request.get("/")).map { (status, body) =>
        status shouldBe 500
        body shouldBe Some("Internal Server Error")
      }
    }
  }

  test("should round-trip request and response headers") {
    NodeServerConfig()
      .withHandler { request =>
        val echoed = request.header("X-Echo").getOrElse("none")
        Response.ok("ok").addHeader("X-Echoed", echoed)
      }
      .withPort(0)
      .startAndAwait { server =>
        asyncClient(server)
          .send(Request.get("/headers").addHeader("X-Echo", "ping"))
          .map { response =>
            response.statusCode shouldBe 200
            response.header("X-Echoed") shouldBe Some("ping")
          }
      }
  }

  test("should return 404 from the default handler") {
    NodeServerConfig()
      .withPort(0)
      .startAndAwait { server =>
        statusAndBody(server, Request.get("/missing")).map { (status, _) =>
          status shouldBe 404
        }
      }
  }

  test("should report a bound ephemeral port once ready") {
    NodeServerConfig()
      .withPort(0)
      .startAndAwait { server =>
        import wvlet.uni.rx.Rx
        Rx.single {
          (server.localPort > 0) shouldBe true
          server.isRunning shouldBe true
        }
      }
  }

  test("should reject the synchronous start(block) on Node") {
    // Node binds asynchronously, so the sync block form would run before the server is listening.
    Seq[HttpServerConfigBase](NodeServerConfig().withPort(0), Http.server.withPort(0)).foreach {
      config =>
        var ran = false
        val e   = intercept[UnsupportedOperationException] {
          config.start { _ =>
            ran = true
          }
        }
        e.getMessage shouldContain "startAndAwait"
        ran shouldBe false
    }
  }

  test("should answer an asynchronous handler with its value, not 404") {
    NodeServerConfig()
      .withRxHandler { _ =>
        // Rx.future used to report a spurious completion while pending, which the server
        // answered with 404 before the handler's value arrived
        val p = scala.concurrent.Promise[Response]()
        scala.scalajs.js.timers.setTimeout(10)(p.success(Response.ok("async")))
        Rx.future(p.future)
      }
      .withPort(0)
      .startAndAwait { server =>
        statusAndBody(server, Request.get("/")).map { (status, body) =>
          status shouldBe 200
          body shouldBe Some("async")
        }
      }
  }

  test("should stream Server-Sent Events") {
    import wvlet.uni.rx.{OnCompletion, OnFailure, OnError, OnNext, Rx, RxRunner}
    import scala.concurrent.Promise

    val events = Seq(ServerSentEvent.data("hello"), ServerSentEvent.data("world"))
    NodeServerConfig()
      .withRxHandler { _ =>
        Rx.single(Response.eventStream(Rx.fromSeq(events)))
      }
      .withPort(0)
      .startAndAwait { server =>
        // Collect the streamed events into a single terminal value (the test framework completes
        // on the first emission, so aggregate via the stream's OnCompletion).
        val received = Promise[Seq[String]]()
        val buffer   = scala.collection.mutable.ListBuffer.empty[String]
        RxRunner.run(asyncClient(server).sendSSE(Request.get("/events"))) {
          case OnNext(event) =>
            buffer += event.asInstanceOf[ServerSentEvent].data
          case OnFailure(e) =>
            received.failure(e)
          case OnCompletion =>
            received.success(buffer.toSeq)
        }
        Rx.future(received.future)
          .map { data =>
            data shouldBe Seq("hello", "world")
          }
      }
  }

  test("stream bytes, and cut the body when their source fails") {
    import wvlet.uni.rx.{OnCompletion, OnFailure, OnNext, RxRunner}
    import scala.concurrent.Promise

    val chunks = Seq.tabulate(20)(i => Array.tabulate(i * 997)(j => (i + j).toByte))
    NodeServerConfig()
      .withRxHandler { req =>
        val whole: Rx[Array[Byte]] = Rx.fromSeq(chunks)
        val body                   =
          if req.path == "/broken" then
            whole.concat(Rx.exception(IllegalStateException("broken source")))
          else
            whole
        Rx.single(Response.byteStream(body, ContentType("application/x-test")))
      }
      .withPort(0)
      .startAndAwait { server =>
        var contentType = Option.empty[String]
        // The bytes received, and whether the body failed
        def read(path: String): Rx[(Seq[Byte], Boolean)] =
          val end   = Promise[(Seq[Byte], Boolean)]()
          val bytes = Seq.newBuilder[Byte]
          RxRunner.run(
            asyncClient(server).sendStreaming(
              Request.get(path),
              r => contentType = r.contentType.map(_.fullType)
            )
          ) {
            case OnNext(chunk) =>
              bytes ++= chunk.asInstanceOf[Array[Byte]]
            case OnFailure(_) =>
              end.trySuccess((bytes.result(), true))
            case OnCompletion =>
              end.trySuccess((bytes.result(), false))
          }
          Rx.future(end.future)

        read("/whole").flatMap { result =>
          result shouldBe (chunks.flatten, false)
          contentType shouldBe Some("application/x-test")
          read("/broken").map(_._2 shouldBe true)
        }
      }
  }

  test("abort the fetch and stop the server stream when the client cancels") {
    import wvlet.uni.rx.{Cancelable, OnNext, RxRunner}
    import scala.concurrent.Promise

    val serverCancelled = Promise[Boolean]()
    // An endless stream: it ends only when the server cancels it
    val ticks = Rx.variable(ServerSentEvent.data("tick"))
    NodeServerConfig()
      .withRxHandler { _ =>
        Rx.single(Response.eventStream(ticks.onCancel(serverCancelled.trySuccess(true))))
      }
      .withPort(0)
      .startAndAwait { server =>
        var subscription = Cancelable.empty
        subscription =
          RxRunner.run(asyncClient(server).sendSSE(Request.get("/events"))) {
            case OnNext(_) =>
              subscription.cancel
            case _ =>
          }
        Rx.future(serverCancelled.future)
          .map { cancelled =>
            cancelled shouldBe true
          }
      }
  }

  test("stream to an HTTP/1.0 client without chunks and close the connection") {
    import scala.scalajs.js
    val events = Seq(ServerSentEvent.data("hello"), ServerSentEvent.data("world"))
    NodeServerConfig()
      .withRxHandler { _ =>
        // A handler may copy the headers of an upstream response
        Rx.single(
          Response.eventStream(Rx.fromSeq(events)).addHeader(HttpHeader.TransferEncoding, "chunked")
        )
      }
      .withPort(0)
      .startAndAwait { server =>
        val result = scala.concurrent.Promise[String]()
        val socket = NodeModules.builtin("net").connect(server.localPort, "127.0.0.1")
        var text   = ""
        socket.setEncoding("latin1")
        val onData: js.Function1[String, Unit] = chunk => text += chunk
        val onEnd: js.Function0[Unit]          = () => result.trySuccess(text)
        socket.on("data", onData)
        socket.on("end", onEnd)
        socket.write("GET / HTTP/1.0\r\nHost: localhost\r\nConnection: keep-alive\r\n\r\n")
        Rx.future(result.future)
          .map { text =>
            val split = text.indexOf("\r\n\r\n")
            val head  = text.substring(0, split).toLowerCase
            head shouldNotContain "transfer-encoding"
            head shouldContain "connection: close"
            text.substring(split + 4) shouldBe "data: hello\n\ndata: world\n\n"
          }
      }
  }

  test("stop the server stream when the client refuses an SSE line over its limit") {
    import scala.concurrent.Promise

    val serverCancelled = Promise[Boolean]()
    val tooLong         = "x" * (ServerSentEventParser.DefaultMaxLineLength + 1)
    // An endless stream: it ends only when the server cancels it
    val events = Rx.variable(ServerSentEvent.data(tooLong))
    NodeServerConfig()
      .withRxHandler { _ =>
        Rx.single(Response.eventStream(events.onCancel(serverCancelled.trySuccess(true))))
      }
      .withPort(0)
      .startAndAwait { server =>
        asyncClient(server)
          .sendSSE(Request.get("/events"))
          .transform(_.failed.toOption)
          .flatMap { e =>
            e shouldMatch { case Some(_: ServerSentEventParser.EventTooLargeException) =>
            }
            Rx.future(serverCancelled.future).map(_ shouldBe true)
          }
      }
  }

  test("start a streaming fetch only when it is subscribed") {
    import scala.concurrent.Promise

    var requests = 0
    NodeServerConfig()
      .withHandler { _ =>
        requests += 1
        Response.ok("hello")
      }
      .withPort(0)
      .startAndAwait { server =>
        val client = asyncClient(server)
        // Never subscribed: no request is sent
        client.sendStreaming(Request.get("/unused"))
        client
          .sendStreaming(Request.get("/used"))
          .flatMap(_ => Rx.empty[Unit])
          .concat(Rx.single(()))
          .map { _ =>
            requests shouldBe 1
          }
      }
  }

  test("serve static files through Http.server and keep traversal out") {
    import wvlet.uni.io.FileSystem
    val dir  = FileSystem.createTempDirectory("node-static")
    val site = dir / "site"
    FileSystem.createDirectory(site)
    FileSystem.writeString(site / "app.js", "console.log(1)")
    FileSystem.writeString(dir / "secret.txt", "outside")
    Http
      .server
      .withPort(0)
      .withFilter(StaticFiles(site.path))
      .withHandler(_ => Response.ok("api"))
      .startAndAwait { server =>
        val client = asyncClient(server)
        for
          file <- client.send(Request.get("/app.js"))
          // %2e%2e reaches the server undecoded; the client doesn't normalize it away
          traversal <- statusAndBody(server, Request.get("/%2e%2e/secret.txt"))
          api       <- client.send(Request.post("/app.js"))
          cached    <- client.send(
            Request.get("/app.js").addHeader(HttpHeader.IfNoneMatch, file.header("ETag").get)
          )
        yield
          file.contentAsString shouldBe Some("console.log(1)")
          file.header("Content-Type") shouldBe Some("text/javascript; charset=utf-8")
          file.header("X-Content-Type-Options") shouldBe Some("nosniff")
          traversal shouldBe (200, Some("api"))
          api.contentAsString shouldBe Some("api")
          file.header("Cache-Control") shouldBe Some("no-cache")
          cached.status shouldBe HttpStatus.NotModified_304
          cached.contentAsString shouldBe None
      }
  }

  test("stream static files and answer a Range with 206") {
    import wvlet.uni.io.FileSystem
    val dir  = FileSystem.createTempDirectory("node-static-range")
    val data = Array.tabulate(300 * 1024 + 7)(i => (i * 31 % 251).toByte)
    FileSystem.writeBytes(dir / "big.bin", data)
    Http
      .server
      .withPort(0)
      .withFilter(StaticFiles(dir.path))
      .withHandler(_ => Response.notFound)
      .startAndAwait { server =>
        val client = asyncClient(server)
        for
          whole   <- client.send(Request.get("/big.bin"))
          partial <- client.send(
            Request.get("/big.bin").addHeader(HttpHeader.Range, "bytes=200000-200009")
          )
          missing <- statusAndBody(
            server,
            Request.get("/big.bin").addHeader(HttpHeader.Range, s"bytes=${data.length}-")
          )
        yield
          whole.status shouldBe HttpStatus.Ok_200
          whole.header("Content-Length") shouldBe Some(data.length.toString)
          whole.header("Accept-Ranges") shouldBe Some("bytes")
          whole.contentAsBytes.exists(_.sameElements(data)) shouldBe true
          partial.status shouldBe HttpStatus.PartialContent_206
          partial.header("Content-Range") shouldBe Some(s"bytes 200000-200009/${data.length}")
          partial.contentAsBytes.exists(_.sameElements(data.slice(200000, 200010))) shouldBe true
          missing._1 shouldBe 416
      }
  }

  test("end an empty FileContent body") {
    import wvlet.uni.io.FileSystem
    val dir = FileSystem.createTempDirectory("node-empty-file")
    FileSystem.writeString(dir / "a.txt", "abc")
    Http
      .server
      .withPort(0)
      .withHandler(_ => Response.ok(HttpContent.FileContent(dir / "a.txt", 1, 0)))
      .startAndAwait { server =>
        asyncClient(server)
          .send(Request.get("/"))
          .map { r =>
            r.status shouldBe HttpStatus.Ok_200
            r.contentAsString.getOrElse("") shouldBe ""
          }
      }
  }

end NodeServerTest
