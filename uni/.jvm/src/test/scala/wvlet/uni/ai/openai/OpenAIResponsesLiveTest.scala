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
package wvlet.uni.ai.openai

import wvlet.uni.ai.Json
import wvlet.uni.ai.JsonCodec
import wvlet.uni.ai.JsonObj
import wvlet.uni.ai.LlmApiException
import wvlet.uni.ai.LlmHttp
import wvlet.uni.ai.TestJson
import wvlet.uni.http.HttpAsyncClient
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.HttpRequest
import wvlet.uni.http.HttpResponse
import wvlet.uni.http.ServerSentEvent
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.OnCompletion
import wvlet.uni.rx.OnFailure
import wvlet.uni.rx.OnNext
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxRunner
import wvlet.uni.test.UniTest

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
  * Calls a live Responses API through [[OpenAIClient]]. Skipped unless `UNI_OPENAI_TEST_BASE_URL`
  * (the API root including `/v1`) is set, along with:
  *
  *   - `UNI_OPENAI_TEST_API_KEY_FILE`: a file holding the API key, read at each run, or
  *     `UNI_OPENAI_TEST_API_KEY`: the key itself
  *   - `UNI_OPENAI_TEST_MODELS`: comma-separated reasoning models that take images (default
  *     `gpt-6-luna`)
  *
  * Replies vary, so these tests check shapes, and that decoding and encoding each reply loses no
  * field, not wording. The scenarios run concurrently, and all of them start even when a filter
  * selects one test.
  */
class OpenAIResponsesLiveTest extends UniTest:
  import OpenAIResponsesLiveTest.*
  import ResponseStreamEvent as E

  private def env(name: String): Option[String] = sys.env.get(name).map(_.trim).filter(_.nonEmpty)

  private val baseUrl = env("UNI_OPENAI_TEST_BASE_URL")
  private val models  =
    env("UNI_OPENAI_TEST_MODELS")
      .getOrElse("gpt-6-luna")
      .split(",")
      .map(_.trim)
      .filter(_.nonEmpty)
      .toSeq

  private lazy val apiKey: Option[String] = env("UNI_OPENAI_TEST_API_KEY_FILE")
    .map(f => Files.readString(Path.of(f)).trim)
    .orElse(env("UNI_OPENAI_TEST_API_KEY"))

  private lazy val executor = Executors.newFixedThreadPool(8)
  private lazy val started  = scenarios.result().map((name, body) => name -> start(body)).toMap
  private val scenarios     = Seq.newBuilder[(String, () => Unit)]

  private def start(body: () => Unit): Future[Unit] =
    Future(body())(using ExecutionContext.fromExecutor(executor))

  override protected def afterAll: Unit =
    if baseUrl.isDefined then
      executor.shutdownNow()

  private def scenario(name: String)(body: Recorder => Unit): Unit =
    scenarios += name -> { () =>
      val recorder = Recorder(LlmHttp.newClient)
      try body(recorder)
      finally recorder.close()
    }
    test(name) {
      if baseUrl.isEmpty then
        skip("Set UNI_OPENAI_TEST_BASE_URL to call a live Responses API")
      Await.result(started(name), 3.minutes)
    }

  private def client(http: Recorder): OpenAIClient = OpenAIClient(
    OpenAIConfig(apiKey, baseUrl.get),
    http
  )

  /** Send the request, and check that the decoded reply keeps every field */
  private def call(http: Recorder, r: ResponsesRequest): Response =
    val reply = client(http).responses(r).await
    lostFields(http.bodies.last, JsonCodec[Response].toJson(reply)) shouldBe Nil
    reply

  /** Check that the decoded events keep every field */
  private def checkFields(http: Recorder, events: Seq[ResponseStreamEvent]): Unit =
    val raw = http.events
    raw.size shouldBe events.size
    raw
      .zip(events)
      .flatMap((data, e) =>
        lostFields(data, JsonCodec[ResponseStreamEvent].toJson(e)).map(p => s"${e.eventType}: ${p}")
      )
      .distinct shouldBe Nil

  /** Stream the reply, and check the events against the final response they build */
  private def callStream(http: Recorder, r: ResponsesRequest): Response =
    val events = readAll(client(http).streamResponses(r))
    checkFields(http, events)
    // A type that Uni doesn't model keeps its JSON, but callers can't read it
    events
      .collect { case u: E.Unknown =>
        u.eventType
      }
      .distinct shouldBe Nil
    events.map(_.sequenceNumber) shouldBe events.map(_.sequenceNumber).sorted

    val last =
      events.last match
        case E.Lifecycle(t, response, _, _)
            if t != "response.created" && t != "response.in_progress" =>
          response
        case other =>
          fail(s"the stream ended with ${other.eventType}")
    checkDeltas(events, last)
    last

  end callStream

  private def checkDeltas(events: Seq[ResponseStreamEvent], last: Response): Unit =
    val done = events.collect { case E.OutputItem("response.output_item.done", i, item, _, _) =>
      i -> item
    }
    // The index of an item is its position in the final output
    done.foreach((i, item) => withoutSecrets(last.output(i)) shouldBe withoutSecrets(item))

    def deltas(tpe: String, output: Int, index: Int): String =
      events
        .collect { case E.TextDelta(`tpe`, _, `output`, `index`, d, _, _) =>
          d
        }
        .mkString
    def dones(tpe: String, output: Int, index: Int): Seq[String] = events.collect {
      case E.TextDone(`tpe`, _, `output`, `index`, t, _, _) =>
        t
    }
    last
      .output
      .zipWithIndex
      .foreach {
        case (m: Item.Message, oi) =>
          m.content
            .zipWithIndex
            .foreach { (part, ci) =>
              deltas(E.OutputTextDelta, oi, ci) shouldBe textOf(part)
              dones(E.OutputTextDone, oi, ci).foreach(_ shouldBe textOf(part))
            }
        case (f: Item.FunctionCall, oi) =>
          deltas(E.FunctionArgumentsDelta, oi, 0) shouldBe f.arguments
          dones(E.FunctionArgumentsDone, oi, 0) shouldBe Seq(f.arguments)
        case (r: Item.Reasoning, oi) =>
          r.summary
            .zipWithIndex
            .foreach { (s, si) =>
              deltas(E.ReasoningSummaryDelta, oi, si) shouldBe s.text
            }
        case _ =>
      }

  end checkDeltas

  private def textOf(p: ContentPart): String =
    JsonCodec[ContentPart].encode(p) match
      case o: JSONObject =>
        o.get("text")
          .collect { case JSONString(s) =>
            s
          }
          .getOrElse("")
      case _ =>
        ""

  // Encrypted reasoning may be encrypted again for each event
  private def withoutSecrets(i: Item): String =
    i match
      case r: Item.Reasoning =>
        JsonCodec[Item].toJson(r.copy(encryptedContent = r.encryptedContent.map(_ => "x")))
      case other =>
        JsonCodec[Item].toJson(other)

  private val weather = Tool.Function(
    "get_weather",
    Some(
      JSON.parseAny(
        """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"],"additionalProperties":false}"""
      )
    ),
    Some("Get the current weather of a city"),
    Some(true)
  )

  models.foreach { model =>
    def request(text: String) = ResponsesRequest(model, Seq(Item.user(text)))
      .withStore(false)
      .withMaxOutputTokens(3000)

    Seq(false, true).foreach { streaming =>
      val mode =
        s"${model}, ${
            if streaming then
              "streamed"
            else
              "at once"
          }"
      def send(http: Recorder, r: ResponsesRequest): Response =
        if streaming then
          callStream(http, r)
        else
          call(http, r)

      scenario(s"text (${mode})") { http =>
        val r = send(http, request("Say hi in one short sentence."))
        r.status shouldBe ResponseStatus.Completed
        r.outputText.trim shouldNotBe ""
        (r.createdAt > 0) shouldBe true
        r.usage.exists(u => u.inputTokens > 0 && u.outputTokens > 0) shouldBe true
        r.usage.map(u => u.inputTokens + u.outputTokens) shouldBe r.usage.map(_.totalTokens)
      }

      scenario(s"reasoning summaries (${mode})") { http =>
        val puzzle = request(
          "Five houses in a row have different colors. The green house is directly right of the " +
            "white one, the red one is in the middle, the blue one is next to the yellow one, " +
            "and the yellow one is not at an end. List every possible order."
        ).withMaxOutputTokens(8000).withReasoning(ReasoningConfig(Some("high"), Some("detailed")))
        // A model leaves out the summary now and then
        val summary = Iterator
          .continually(send(http, puzzle))
          .take(3)
          .map { r =>
            r.usage.flatMap(_.reasoningTokens).exists(_ > 0) shouldBe true
            r.output
              .collect { case r: Item.Reasoning =>
                r.summary
              }
              .flatten
          }
          .find(_.nonEmpty)
        summary.exists(_.forall(_.text.nonEmpty)) shouldBe true
      }

      scenario(s"parallel tool calls and later turns without storage (${mode})") { http =>
        val first = request(
          "Work out 17*23*31 step by step. Then get the weather of Tokyo and of Paris, " +
            "with both tool calls in parallel. Then report the product and both temperatures."
        ).withTools(Seq(weather))
          .withReasoning(ReasoningConfig(Some("medium"), Some("detailed")))
          .withInclude(Seq(ResponsesConverter.EncryptedReasoning))
        val r1 = send(http, first)
        r1.functionCalls.size shouldBe 2
        r1.functionCalls.map(_.callId).distinct.size shouldBe 2
        r1.functionCalls.foreach(c => JsonObj(JSON.parse(c.arguments)).has("city") shouldBe true)
        val reasoning = r1
          .output
          .collect { case r: Item.Reasoning =>
            r
          }
        reasoning.nonEmpty shouldBe true
        reasoning.forall(_.encryptedContent.exists(_.nonEmpty)) shouldBe true

        val outputs = r1
          .functionCalls
          .zipWithIndex
          .map {
            case (c, 0) =>
              Item.FunctionCallOutput(c.callId, JSONString("""{"temperature_c":21}"""))
            case (c, _) =>
              Item.FunctionCallOutput(
                c.callId,
                JsonCodec[Seq[ContentPart]].encode(
                  Seq(ContentPart.InputText("""{"temperature_c":13}"""))
                )
              )
          }
        val second = first.withInput(first.input ++ r1.output ++ outputs)
        val r2     = send(http, second)
        r2.status shouldBe ResponseStatus.Completed
        r2.outputText shouldContain "21"
        r2.outputText shouldContain "13"

        // A third turn sends an assistant message back too
        val r3 = send(
          http,
          second.withInput(second.input ++ r2.output :+ Item.user("Which one is warmer?"))
        )
        r3.outputText shouldContain "Tokyo"
      }

      scenario(s"an image (${mode})") { http =>
        val input = Item.Message(
          "user",
          Seq(
            ContentPart.InputText("Which color fills this image? Answer in one word."),
            ContentPart.InputImage(Some(redSquare), detail = Some("low"))
          )
        )
        val r = send(http, request("").withInput(Seq(input)))
        r.outputText.toLowerCase shouldContain "red"
      }

      scenario(s"structured output (${mode})") { http =>
        val r = send(
          http,
          request("Tokyo is the capital of Japan.").withExtra(
            "text",
            JSON.parseAny("""{"format":{"type":"json_schema","name":"capital","strict":true,"schema":{
                |"type":"object","properties":{"city":{"type":"string"},"country":{"type":"string"}},
                |"required":["city","country"],"additionalProperties":false}}}""".stripMargin)
          )
        )
        TestJson.parse(r.outputText) shouldBe
          TestJson.parse("""{"city":"Tokyo","country":"Japan"}""")
      }

      scenario(s"a custom tool (${mode})") { http =>
        val sql = JSON.parseAny(
          """{"type":"custom","name":"run_sql","description":"Runs one SQL statement, given as plain text"}"""
        )
        val r1 = send(
          http,
          request("Count the rows of the table users.")
            .withTools(Seq(JsonCodec[Tool].decode(sql)))
            .withToolChoice(ToolChoice.Required)
        )
        val call = r1
          .output
          .collectFirst {
            case Item.Unknown(raw) if raw.get("input").isDefined =>
              JsonObj(raw)
          }
          .getOrElse(fail("no custom tool call"))
        call.str("input") shouldNotBe ""
      }

      scenario(s"log probabilities (${mode})") { http =>
        val logged = request("Say hi.")
          .withReasoning(ReasoningConfig(Some("none")))
          .withInclude(Seq("message.output_text.logprobs"))
        try
          client(http).responses(logged).await
        catch
          case e: LlmApiException if e.statusCode == 400 =>
            skip(s"${model} can't return log probabilities: ${e.getMessage}")
        val r        = send(http, logged)
        val logprobs =
          r.output
            .collect { case m: Item.Message =>
              m.content
            }
            .flatten
            .collect { case t: ContentPart.OutputText =>
              t.extra.get("logprobs")
            }
            .flatten
        logprobs.exists {
          case JSONArray(xs) =>
            xs.nonEmpty
          case _ =>
            false
        } shouldBe true
      }

      scenario(s"max_output_tokens (${mode})") { http =>
        val r = send(http, request("Write a story of 500 words.").withMaxOutputTokens(32))
        r.status shouldBe ResponseStatus.Incomplete
        r.incompleteReason shouldBe Some("max_output_tokens")
      }
    }
  }

  Seq(false, true).foreach { streaming =>
    val mode =
      if streaming then
        "streamed"
      else
        "at once"
    // A server that has started to stream reports the error as an event
    def failure(http: Recorder, r: ResponsesRequest): (String, Option[String]) =
      try
        if streaming then
          val events = readAll(client(http).streamResponses(r))
          checkFields(http, events)
          events
            .collectFirst { case e: E.Error =>
              (e.error.message, e.error.code)
            }
            .getOrElse(fail("the stream has no error"))
        else
          val reply = client(http).responses(r).await
          fail(s"the request succeeded with status ${reply.status}")
      catch
        case e: LlmApiException =>
          (e.statusCode >= 400 && e.statusCode < 500) shouldBe true
          e.isRetryable shouldBe false
          (e.getMessage, e.errorType)

    scenario(s"an unknown model is an error (${mode})") { http =>
      val (message, code) = failure(http, ResponsesRequest("no-such-model", Seq(Item.user("hi"))))
      message shouldContain "no-such-model"
      code.exists(_.nonEmpty) shouldBe true
    }

    scenario(s"an invalid request is an error (${mode})") { http =>
      val (message, code) = failure(
        http,
        ResponsesRequest(models.head, Seq(Item.user("hi"))).withReasoning(
          ReasoningConfig(Some("no-such-effort"))
        )
      )
      message shouldContain "no-such-effort"
      code.exists(_.nonEmpty) shouldBe true
    }
  }

end OpenAIResponsesLiveTest

object OpenAIResponsesLiveTest:

  /** Keeps the raw replies that pass through a client */
  class Recorder(http: HttpAsyncClient) extends HttpAsyncClient:
    private val bodyQueue  = ConcurrentLinkedQueue[String]()
    private val eventQueue = ConcurrentLinkedQueue[String]()

    def bodies: Seq[String] = bodyQueue.asScala.toSeq

    /** The events of the last streamed reply */
    def events: Seq[String] = eventQueue.asScala.toSeq

    override def config: HttpClientConfig = http.config

    override def send(request: HttpRequest): Rx[HttpResponse] = http
      .send(request)
      .map { r =>
        bodyQueue.add(r.contentAsString.getOrElse(""))
        r
      }

    override def sendStreaming(request: HttpRequest): Rx[Array[Byte]] = http.sendStreaming(request)

    override def sendSSE(request: HttpRequest): Rx[ServerSentEvent] =
      eventQueue.clear()
      http
        .sendSSE(request)
        .map { e =>
          if e.data.nonEmpty && e.data != "[DONE]" then
            eventQueue.add(e.data)
          e
        }

    override def close(): Unit = http.close()

    override def withConfig(config: HttpClientConfig): HttpAsyncClient = Recorder(
      http.withConfig(config)
    )

    override def withMaxRetry(maxRetries: Int): HttpAsyncClient = Recorder(
      http.withMaxRetry(maxRetries)
    )

    override def noRetry: HttpAsyncClient = Recorder(http.noRetry)

  end Recorder

  /** Wait for the whole stream, or throw its error */
  def readAll[A](rx: Rx[A]): Seq[A] =
    val values = ConcurrentLinkedQueue[A]()
    val end    = Promise[Unit]()
    val c      =
      RxRunner.run(rx) {
        case OnNext(v) =>
          values.add(v.asInstanceOf[A])
        case OnFailure(e) =>
          end.tryFailure(e)
        case OnCompletion =>
          end.trySuccess(())
      }
    try Await.result(end.future, 2.minutes)
    finally c.cancel
    values.asScala.toSeq

  // Decoded to None and Nil, so encoding leaves them out: the usage of a response in progress, and
  // the content of a reasoning item without reasoning text
  private val emptyFields = Set[(String, JSONValue)](
    "usage"   -> JSONNull(),
    "content" -> JSONArray(IndexedSeq.empty)
  )

  /** Paths of the fields of `raw` that `encoded` lacks or changes. */
  def lostFields(raw: String, encoded: String): Seq[String] =
    def diff(path: String, a: JSONValue, b: JSONValue): Seq[String] =
      (a, b) match
        case (x: JSONObject, y: JSONObject) =>
          x.v
            .flatMap { (k, v) =>
              y.get(k) match
                case Some(w) =>
                  diff(s"${path}.${k}", v, w)
                case None if emptyFields.contains(k -> v) =>
                  Nil
                case None =>
                  Seq(s"${path}.${k} is lost")
            }
        case (JSONArray(xs), JSONArray(ys)) if xs.size == ys.size =>
          xs.zip(ys).flatMap((x, y) => diff(s"${path}[]", x, y))
        case (JSONLong(x), JSONDouble(y)) if x.toDouble == y =>
          Nil
        case (JSONDouble(x), JSONLong(y)) if x == y.toDouble =>
          Nil
        case _ if a == b =>
          Nil
        case _ =>
          Seq(s"${path} changed")
    diff("$", JSON.parseAny(raw), JSON.parseAny(encoded)).distinct

  /** A small PNG image as a `data:` URL */
  private lazy val redSquare: String =
    val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
    val g     = image.createGraphics()
    g.setColor(Color.RED)
    g.fillRect(0, 0, 64, 64)
    g.dispose()
    val out = ByteArrayOutputStream()
    ImageIO.write(image, "png", out)
    s"data:image/png;base64,${Base64.getEncoder.encodeToString(out.toByteArray)}"

end OpenAIResponsesLiveTest
