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

import wvlet.uni.auth.IdentityApi
import wvlet.uni.auth.OAuthClient
import wvlet.uni.auth.OAuthTokens
import wvlet.uni.http.rpc.RPCClient
import wvlet.uni.rx.{OnCompletion, OnFailure, OnNext, Rx, RxDeferred, RxRunner}
import wvlet.uni.test.UniTest

/**
  * Redirects followed by the default clients against an in-process server. Runs on the JVM,
  * Node.js, and Scala Native (see the subclasses in `.jvm`, `.js`, and `.native`).
  */
abstract class HttpRedirectSuite extends UniTest:

  private val apiKeyHeaders = Seq("x-api-key", "x-goog-api-key", "x-amz-security-token")

  // Mixed case, since header names are case-insensitive
  private def withApiKeys(req: Request): Request = req
    .addHeader("X-Api-Key", "k1")
    .addHeader("x-goog-api-key", "k2")
    .addHeader("X-Amz-Security-Token", "k3")

  protected def handle(port: => Int)(req: Request): Response =
    def echo = Response
      .ok
      .withTextContent(
        Seq(
          req.method.toString,
          req.uri,
          req.content.toContentString,
          req.header(HttpHeader.Authorization).getOrElse("-"),
          req.header(HttpHeader.Cookie).getOrElse("-")
        ).mkString("|")
      )
    def keys = apiKeyHeaders.map(req.header(_).getOrElse("-")).mkString("|")
    req.path match
      case "/keys" =>
        Response.ok.withTextContent(keys)
      case "/key-events" =>
        Response.eventStream(Rx.single(ServerSentEvent.data(keys)))
      case p if p.startsWith("/same/") =>
        Response.redirect(p.stripPrefix("/same"))
      case p if p.startsWith("/cross/") =>
        Response.redirect(s"http://127.0.0.1:${port}${p.stripPrefix("/cross")}")
      case "/found" =>
        Response.redirect("/echo")
      case "/dir/relative" =>
        Response.redirect("echo?q=1")
      case "/see-other" =>
        Response.seeOther("/echo")
      case "/temporary" =>
        Response.temporaryRedirect("/echo")
      case "/loop" =>
        Response.redirect("/loop")
      case p if p.endsWith("/whoAmI") =>
        Response.redirect("/echo")
      case "/cross" =>
        Response.redirect(s"http://127.0.0.1:${port}/echo")
      case "/events" =>
        Response.eventStream(Rx.fromSeq(Seq("a", "b").map(ServerSentEvent.data(_))))
      case "/old-events" =>
        Response.redirect("/events")
      case "/no-location" =>
        Response(HttpStatus.Found_302)
      case _ =>
        echo
    end match

  end handle

  protected def withServer[A](body: String => Rx[A]): Rx[A] =
    var port = 0
    Http
      .server
      .withPort(0)
      .withHandler(handle(port))
      .startAndAwait { server =>
        port = server.localPort
        body(s"http://localhost:${port}")
      }

  private def client(base: String) = Http.client.noRetry.withBaseUri(base).newAsyncClient

  test("follow a redirect") {
    withServer { base =>
      client(base)
        .send(Request.get("/found"))
        .map { r =>
          r.statusCode shouldBe 200
          r.contentAsString shouldBe Some("GET|/echo||-|-")
        }
    }
  }

  test("resolve a relative location against the request URI") {
    withServer { base =>
      client(base)
        .send(Request.get("/dir/relative"))
        .map(_.contentAsString shouldBe Some("GET|/dir/echo?q=1||-|-"))
    }
  }

  test("turn a POST or PUT into a GET on 303 and keep a POST on 307") {
    withServer { base =>
      val http = client(base)
      http
        .send(Request.post("/see-other").withTextContent("body"))
        .flatMap { r =>
          r.contentAsString shouldBe Some("GET|/echo||-|-")
          http.send(Request.post("/temporary").withTextContent("body"))
        }
        .flatMap { r =>
          r.contentAsString shouldBe Some("POST|/echo|body|-|-")
          http.send(Request.put("/see-other").withTextContent("body"))
        }
        .map(_.contentAsString shouldBe Some("GET|/echo||-|-"))
    }
  }

  test("return the redirect with noFollowRedirects") {
    withServer { base =>
      Http
        .client
        .noRetry
        .noFollowRedirects
        .withBaseUri(base)
        .newAsyncClient
        .send(Request.get("/found"))
        .map { r =>
          r.status shouldBe HttpStatus.Found_302
          r.location shouldBe Some("/echo")
        }
    }
  }

  test("fail after maxRedirects") {
    withServer { base =>
      Http
        .client
        .noRetry
        .withMaxRedirects(3)
        .withBaseUri(base)
        .newAsyncClient
        .send(Request.get("/loop"))
        .map(_ => fail("expected too many redirects"))
        .recover { case e: HttpException =>
          e.errorCode shouldBe HttpErrorCode.TooManyRedirects
        }
    }
  }

  test("an RPC call fails on a redirect it does not follow") {
    withServer { base =>
      val http = Http.client.noRetry.noFollowRedirects.withBaseUri(base).newAsyncClient
      RPCClient
        .of[IdentityApi]
        .newAsyncClient(http)
        .call[String]("whoAmI")
        .map(_ => fail("expected an HttpException"))
        .recover { case e: HttpException =>
          e.statusCode shouldBe Some(302)
        }
    }
  }

  test("send no credential across origins") {
    // localhost and 127.0.0.1 are different origins
    withServer { base =>
      val store = OAuthClient("my-app", s"${base}/token").tokenStore
      store.save(OAuthTokens("t1"))
      val http = Http.client.noRetry.withAsyncRequestFilter(store.bearerFilter(base)).newAsyncClient
      http
        .send(Request.get(s"${base}/found"))
        .flatMap { r =>
          r.contentAsString shouldBe Some("GET|/echo||Bearer t1|-")
          http.send(
            Request
              .get(s"${base}/cross")
              .withAuthorization("Basic secret")
              .addHeader(HttpHeader.Cookie, "c=1")
          )
        }
        .map(_.contentAsString shouldBe Some("GET|/echo||-|-"))
    }
  }

  test("send no API key across origins") {
    withServer { base =>
      def get(path: String) = client(base)
        .send(withApiKeys(Request.get(path)))
        .map(_.contentAsString.getOrElse(""))
      for
        same  <- get("/same/keys")
        cross <- get("/cross/keys")
        // A key dropped on the way out stays dropped
        twice <- get("/cross/same/keys")
      yield
        same shouldBe "k1|k2|k3"
        cross shouldBe "-|-|-"
        twice shouldBe "-|-|-"
    }
  }

  /** Every value of the stream, and its failure */
  private def collect[A](rx: Rx[A]): Rx[(Seq[A], Option[Throwable])] =
    val values = Seq.newBuilder[A]
    val end    = RxDeferred[(Seq[A], Option[Throwable])]()
    RxRunner.run(rx) {
      case OnNext(v) =>
        values += v.asInstanceOf[A]
      case OnFailure(e) =>
        end.complete((values.result(), Some(e))).run()
      case OnCompletion =>
        end.complete((values.result(), None)).run()
    }
    end.get

  // The two forms of sendStreaming take different paths in the channels
  private val streams: Seq[(String, (HttpAsyncClient, Request) => Rx[Array[Byte]])] = Seq(
    "sendStreaming"               -> (_.sendStreaming(_)),
    "sendStreaming with the head" -> (_.sendStreaming(_, _ => ()))
  )

  for (name, stream) <- streams do
    def text(http: HttpAsyncClient, req: Request): Rx[String] = collect(stream(http, req)).map {
      (chunks, failure) =>
        failure shouldBe None
        String(chunks.toArray.flatten, "UTF-8")
    }

    test(s"follow redirects with the rules of send (${name})") {
      withServer { base =>
        val http = client(base)
        for
          found     <- text(http, Request.get("/found"))
          relative  <- text(http, Request.get("/dir/relative"))
          seeOther  <- text(http, Request.post("/see-other").withTextContent("body"))
          temporary <- text(http, Request.post("/temporary").withTextContent("body"))
        yield
          found shouldBe "GET|/echo||-|-"
          relative shouldBe "GET|/dir/echo?q=1||-|-"
          seeOther shouldBe "GET|/echo||-|-"
          temporary shouldBe "POST|/echo|body|-|-"
      }
    }

    test(s"send no credential across origins (${name})") {
      withServer { base =>
        def get(path: String) = Request
          .get(path)
          .withAuthorization("Basic secret")
          .addHeader(HttpHeader.Cookie, "c=1")
        val store = OAuthClient("my-app", s"${base}/token").tokenStore
        store.save(OAuthTokens("t1"))
        val bearer =
          Http
            .client
            .noRetry
            .withBaseUri(base)
            .withAsyncRequestFilter(store.bearerFilter(base))
            .newAsyncClient
        for
          same        <- text(client(base), get("/found"))
          cross       <- text(client(base), get("/cross"))
          bearerSame  <- text(bearer, Request.get("/found"))
          bearerCross <- text(bearer, Request.get("/cross"))
        yield
          same shouldBe "GET|/echo||Basic secret|c=1"
          cross shouldBe "GET|/echo||-|-"
          bearerSame shouldBe "GET|/echo||Bearer t1|-"
          bearerCross shouldBe "GET|/echo||-|-"
      }
    }

    test(s"send no API key across origins (${name})") {
      withServer { base =>
        for
          same  <- text(client(base), withApiKeys(Request.get("/same/keys")))
          cross <- text(client(base), withApiKeys(Request.get("/cross/keys")))
        yield
          same shouldBe "k1|k2|k3"
          cross shouldBe "-|-|-"
      }
    }

    test(s"fail on a redirect that can't be followed (${name})") {
      withServer { base =>
        val http = Http.client.noRetry.withMaxRedirects(3).withBaseUri(base).newAsyncClient
        for
          loop       <- collect(stream(http, Request.get("/loop")))
          noLocation <- collect(stream(http, Request.get("/no-location")))
        yield
          loop shouldMatch { case (Seq(), Some(e: HttpException)) =>
            e.errorCode shouldBe HttpErrorCode.TooManyRedirects
          }
          noLocation shouldMatch { case (Seq(), Some(e: HttpException)) =>
            e.errorCode shouldBe HttpErrorCode.InvalidResponse
          }
      }
    }

  end for

  test("report only the followed response of a stream") {
    withServer { base =>
      val heads = Seq.newBuilder[Int]
      collect(client(base).sendStreaming(Request.get("/found"), r => heads += r.statusCode)).map {
        _ =>
          heads.result() shouldBe Seq(200)
      }
    }
  }

  test("sendStreaming fails with the redirect with noFollowRedirects") {
    withServer { base =>
      val http  = Http.client.noRetry.noFollowRedirects.withBaseUri(base).newAsyncClient
      val heads = Seq.newBuilder[Int]
      collect(http.sendStreaming(Request.get("/found"), r => heads += r.statusCode)).map {
        (_, failure) =>
          heads.result() shouldBe Seq(302)
          failure shouldMatch { case Some(e: HttpException) =>
            e.statusCode shouldBe Some(302)
          }
      }
    }
  }

  test("sendSSE follows a redirect") {
    withServer { base =>
      val connected = Seq.newBuilder[Int]
      val handler   =
        new ServerSentEventHandler:
          override def onConnect(response: HttpResponse): Unit = connected += response.statusCode
          override def onEvent(event: ServerSentEvent): Unit   = ()
      collect(client(base).sendSSE(Request.get("/old-events").withEventHandler(handler))).map {
        (events, failure) =>
          failure shouldBe None
          events.map(_.data) shouldBe Seq("a", "b")
          connected.result() shouldBe Seq(200)
      }
    }
  }

  test("send no API key across origins (sendSSE)") {
    withServer { base =>
      def get(path: String) = collect(client(base).sendSSE(withApiKeys(Request.get(path))))
      for
        (same, sameFailure)   <- get("/same/key-events")
        (cross, crossFailure) <- get("/cross/key-events")
      yield
        sameFailure shouldBe None
        same.map(_.data) shouldBe Seq("k1|k2|k3")
        crossFailure shouldBe None
        cross.map(_.data) shouldBe Seq("-|-|-")
    }
  }

end HttpRedirectSuite
