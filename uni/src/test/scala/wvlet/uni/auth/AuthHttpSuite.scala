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
package wvlet.uni.auth

import wvlet.uni.http.Http
import wvlet.uni.http.HttpHeader
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.http.ServerSentEvent
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import java.util.concurrent.atomic.AtomicInteger

/**
  * The limits of [[AuthHttp.getJson]] against an in-process server. Runs on the JVM, Node.js, and
  * Scala Native (see the subclasses in `.jvm`, `.js`, and `.native`).
  */
abstract class AuthHttpSuite extends UniTest:

  private val chunkSize = 64 * 1024
  private val chunks    = 1024

  private def withServer[A](handler: Request => Response)(body: String => Rx[A]): Rx[A] = Http
    .server
    .withPort(0)
    .withHandler(handler)
    .startAndAwait(server => body(s"http://localhost:${server.localPort}/doc"))

  private def failure(rx: Rx[?]): Rx[JwtException] = rx
    .map[JwtException](_ => fail("expected a failure"))
    .recover {
      case e: JwtException if e.code == JwtErrorCode.KeyFetchFailed =>
        e
    }

  test("read a document and its Cache-Control header") {
    withServer(_ =>
      Response.ok.withJsonContent("""{"a":"é"}""").setHeader(HttpHeader.CacheControl, "max-age=5")
    ) { uri =>
      AuthHttp
        .getJson(uri, "the document")
        .map { result =>
          result shouldBe ("""{"a":"é"}""", Some("max-age=5"))
        }
    }
  }

  test("read an empty body") {
    withServer(_ => Response.ok) { uri =>
      AuthHttp.getJson(uri, "the document").map(_._1 shouldBe "")
    }
  }

  test("accept a body of the largest size and refuse one more byte") {
    withServer(req =>
      val extra = req.query.toSeq.size
      Response.ok.withTextContent("x" * (AuthHttp.MaxBodyBytes + extra))
    ) { uri =>
      AuthHttp
        .getJson(uri, "the document")
        .flatMap { (body, _) =>
          body.length shouldBe AuthHttp.MaxBodyBytes
          failure(AuthHttp.getJson(s"${uri}?a=1", "the document"))
        }
        .map(_.getMessage shouldContain "larger than")
    }
  }

  test("stop the download of an oversized body") {
    val sent = AtomicInteger(0)
    val data = "x" * chunkSize
    withServer(_ =>
      Response.eventStream(
        Rx.fromSeq(0 until chunks)
          .map { _ =>
            sent.incrementAndGet()
            ServerSentEvent.data(data)
          }
      )
    ) { uri =>
      failure(AuthHttp.getJson(uri, "the document")).map { e =>
        e.getMessage shouldContain "larger than"
        // The rest may sit in socket buffers, but most of the 64 MiB is never produced
        debug(s"sent ${sent.get()} of ${chunks} chunks")
        (sent.get() < chunks) shouldBe true
      }
    }
  }

  test("report an error status without its body") {
    withServer(_ => Response.notFound.withTextContent("secret detail")) { uri =>
      failure(AuthHttp.getJson(uri, "the document")).map { e =>
        e.getMessage shouldContain "HTTP 404"
        e.getMessage shouldNotContain "secret"
      }
    }
  }

  test("time out when the body never ends") {
    val events = Rx.queue[ServerSentEvent]()
    events.put(ServerSentEvent.data("x"))
    withServer(_ => Response.eventStream(events)) { uri =>
      failure(AuthHttp.getJson(uri, "the document", timeoutMillis = 300)).map { e =>
        e.getMessage shouldContain "Timeout"
        Thread.currentThread().getName shouldNotContain "rx-timer"
      }
    }
  }

end AuthHttpSuite
