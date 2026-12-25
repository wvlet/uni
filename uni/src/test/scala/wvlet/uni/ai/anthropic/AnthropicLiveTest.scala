package wvlet.uni.ai.anthropic

import wvlet.uni.ai.*
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import scala.util.Failure
import scala.util.Success

/**
  * Calls a live Messages API and checks that no field of its replies is lost. Skipped unless a key
  * is set:
  *
  *   - `UNI_ANTHROPIC_TEST_API_KEY`, or `UNI_ANTHROPIC_TEST_API_KEY_FILE` with the path of a file
  *     that holds the key
  *   - `UNI_ANTHROPIC_TEST_BASE_URL`: default `https://api.anthropic.com`
  *   - `UNI_ANTHROPIC_TEST_MODEL`: a Claude model with adaptive thinking (default
  *     `claude-haiku-5-5`)
  *   - `UNI_ANTHROPIC_TEST_OTHER_MODELS`: comma-separated models of other vendors, when a gateway
  *     serves them on the same API
  *
  * Failure messages name JSON paths, never the content of a reply.
  */
class AnthropicLiveTest extends UniTest:
  private val env     = LiveTestEnv("UNI_ANTHROPIC_TEST")
  private val baseUrl = env.get("BASE_URL").getOrElse("https://api.anthropic.com")
  private val claude  = env.get("MODEL").getOrElse("claude-haiku-5-5")
  private val models  =
    claude +:
      env.get("OTHER_MODELS").toSeq.flatMap(_.split(',').map(_.trim).filter(_.nonEmpty).toSeq)

  private lazy val http = LlmHttp.newClient

  override protected def afterAll: Unit =
    if env.apiKey.isDefined then
      http.close()

  private def newClient(
      recorder: RecordingHttpClient,
      key: Option[String] = None,
      url: String = baseUrl,
      betas: Seq[String] = Nil
  ): AnthropicClient =
    val k = key
      .orElse(env.apiKey)
      .getOrElse(skip("Set UNI_ANTHROPIC_TEST_API_KEY(_FILE) to call a live Messages API"))
    AnthropicClient(AnthropicConfig(AnthropicHost.Direct(k, url), betas = betas), recorder)

  private def requireKey(): Unit =
    if env.apiKey.isEmpty then
      skip("Set UNI_ANTHROPIC_TEST_API_KEY(_FILE) to call a live Messages API")

  /** Send without streaming, and check that decoding the reply loses nothing */
  private def plain(r: MessagesRequest, betas: Seq[String] = Nil): Rx[MessagesResponse] =
    val recorder = RecordingHttpClient(http)
    newClient(recorder, betas = betas)
      .messages(r)
      .map { m =>
        JsonLoss.ofRoundTrip[MessagesResponse](recorder.body) shouldBe Nil
        m
      }

  /** Stream, check that decoding each event loses nothing, and fold the events into a message */
  private def streamed(r: MessagesRequest, betas: Seq[String] = Nil): Rx[MessagesResponse] =
    val recorder = RecordingHttpClient(http)
    val acc      = MessageAccumulator()
    newClient(recorder, betas = betas)
      .stream(r)
      .tap(acc.add)
      .lastOption
      .toRx
      .map { last =>
        last shouldBe Some(StreamEvent.MessageStop)
        val events = recorder.events.filter(_.data.nonEmpty)
        events.nonEmpty shouldBe true
        events
          .flatMap(e => JsonLoss.ofRoundTrip[StreamEvent](e.data).map(p => s"${e.event}: ${p}"))
          .distinct shouldBe Nil
        // What the final events report must be in the folded message
        val folded = JsonCodec[MessagesResponse].encode(acc.result)
        events
          .map(e => JsonObj(json(e.data)))
          .filter(_.strOrEmpty("type") == "message_delta")
          .lastOption
          .map { d =>
            JsonLoss.paths(d.obj("delta").value, folded) ++
              JsonLoss.paths(d.obj("usage").value, JsonObj(folded).obj("usage").value)
          } shouldBe Some(Nil)
        acc.result
      }

  /** Both ways of sending a request, at the same time */
  private def both(r: MessagesRequest, betas: Seq[String] = Nil)(
      check: MessagesResponse => Unit
  ): Rx[(MessagesResponse, MessagesResponse)] =
    requireKey()
    plain(r, betas)
      .zip(streamed(r, betas))
      .map { (p, s) =>
        Seq(p, s).foreach { m =>
          m.id.nonEmpty shouldBe true
          m.usage.inputTokens > 0 shouldBe true
          m.usage.outputTokens > 0 shouldBe true
          check(m)
        }
        s.stopReason shouldBe p.stopReason
        differentShapes(p, s) shouldBe Nil
        (p, s)
      }

  private def keysOf(v: JSONValue): Set[String] =
    v match
      case JSONObject(fields) =>
        fields.map(_._1).toSet
      case _ =>
        Set.empty

  /** Keys that only one of the messages has, at the top level, in usage, and in each block type */
  private def differentShapes(a: MessagesResponse, b: MessagesResponse): Seq[String] =
    def shape(m: MessagesResponse): Map[String, Set[String]] =
      val blocks = m
        .content
        .groupBy(_.blockType)
        .map { (t, bs) =>
          t -> bs.flatMap(x => keysOf(JsonCodec[ContentBlock].encode(x))).toSet
        }
      blocks ++
        Map(
          "message" -> keysOf(JsonCodec[MessagesResponse].encode(m)),
          "usage"   -> keysOf(JsonCodec[Usage].encode(m.usage))
        )
    val (x, y) = (shape(a), shape(b))
    x.keySet
      .intersect(y.keySet)
      .toSeq
      .flatMap { k =>
        x(k).diff(y(k)).map(f => s"${k}.${f} only without streaming") ++
          y(k).diff(x(k)).map(f => s"${k}.${f} only with streaming")
      }
      .sorted

  private def request(text: String, maxTokens: Int = 1024, model: String = claude) =
    MessagesRequest(model, maxTokens, Seq(Message.user(text)))

  private def json(s: String): JSONValue = JSON.parseAny(s)

  private val weather = Tool.Custom(
    "get_weather",
    json(
      """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"],"additionalProperties":false}"""
    ),
    Some("Get the current weather of one city")
  )

  /** Answer every tool call of `m`, sending its blocks back as they came */
  private def withToolResults(r: MessagesRequest, m: MessagesResponse): MessagesRequest = r
    .withMessages(
      r.messages ++
        Seq(
          Message(Role.Assistant, m.content),
          Message(
            Role.User,
            m.toolUses.map(t => ContentBlock.ToolResult(t.id, Seq(ContentBlock.text("18C, clear"))))
          )
        )
    )

  private def checkWeatherCalls(m: MessagesResponse): Unit =
    m.stopReason shouldBe Some(StopReason.ToolUse)
    m.toolUses.size shouldBe 2
    m.toolUses.map(_.id).distinct.size shouldBe 2
    m.toolUses.map(t => JsonObj(t.input).str("city").take(5)).toSet shouldBe Set("Tokyo", "Paris")

  models.foreach { model =>
    test(s"${model}: text") {
      both(request("Reply with the word hello.", model = model)) { m =>
        m.stopReason shouldBe Some(StopReason.EndTurn)
        m.text.toLowerCase shouldContain "hello"
      }
    }

    test(s"${model}: parallel tool calls and their results") {
      val r = request(
        "Call get_weather for Tokyo and for Paris, both in one turn. Then compare them briefly.",
        maxTokens = 2048,
        model = model
      ).withTools(Seq(weather))
      both(r)(checkWeatherCalls).flatMap { (p, s) =>
        plain(withToolResults(r, p))
          .zip(streamed(withToolResults(r, s)))
          .map { (a, b) =>
            a.text.nonEmpty shouldBe true
            b.text.nonEmpty shouldBe true
          }
      }
    }
  }

  Seq("summarized", "omitted").foreach { display =>
    test(s"thinking (${display}) comes back with a signature and is accepted again") {
      val r = request(
        "Work out 17 * 23 + 19 * 31 step by step, then call get_weather for Tokyo and for Paris in one turn.",
        maxTokens = 4096
      ).withTools(Seq(weather))
        .withThinking(ThinkingConfig.adaptive.withDisplay(display))
        .withExtra("output_config", json("""{"effort":"high"}"""))
      both(r) { m =>
        checkWeatherCalls(m)
        val thoughts = m
          .content
          .collect { case t: ContentBlock.Thinking =>
            t
          }
        thoughts.nonEmpty shouldBe true
        thoughts.forall(_.signature.nonEmpty) shouldBe true
        AnthropicConverter.toLlmUsage(m.usage).reasoningTokens > 0 shouldBe true
        thoughts.exists(_.thinking.nonEmpty) shouldBe (display == "summarized")
      }.flatMap { (p, s) =>
        // The API rejects a thinking block that differs from the one it sent
        plain(withToolResults(r, p))
          .zip(streamed(withToolResults(r, s)))
          .map { (a, b) =>
            a.stopReason shouldBe Some(StopReason.EndTurn)
            b.stopReason shouldBe Some(StopReason.EndTurn)
          }
      }
    }
  }

  test("image input") {
    // A red square of 64 x 64 pixels
    val png =
      "iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAIAAAAlC+aJAAAAS0lEQVR42u3PQQkAAAgAsetfWiP4FgYrsKZeS0BAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEDgsqnc8OJg6Ln3AAAAAElFTkSuQmCC"
    val r = request("").withMessages(
      Seq(
        Message(
          Role.User,
          Seq(
            ContentBlock.Image(Source.Base64("image/png", png)),
            ContentBlock.text("Which color is this image? Answer with one word.")
          )
        )
      )
    )
    both(r)(_.text.toLowerCase shouldContain "red")
  }

  test("citations") {
    val document = json(
      """{"type":"document","title":"Colors","citations":{"enabled":true},
        |"source":{"type":"text","media_type":"text/plain","data":"The grass is green. The sky is blue."}}"""
        .stripMargin
    )
    val r = request("").withMessages(
      Seq(
        Message(
          Role.User,
          Seq(
            JsonCodec[ContentBlock].decode(document),
            ContentBlock.text("What color is the sky? Cite the document.")
          )
        )
      )
    )
    both(r) { m =>
      m.content
        .exists {
          case t: ContentBlock.Text =>
            t.citations.nonEmpty
          case _ =>
            false
        } shouldBe true
    }
  }

  test("a strict tool with eagerly streamed input") {
    val tool = weather.withStrict(true).withExtra("eager_input_streaming", JSONBoolean(true))
    both(request("Call get_weather for Tokyo.").withTools(Seq(tool))) { m =>
      m.toolUses.map(t => JsonObj(t.input).str("city").take(5)) shouldBe Seq("Tokyo")
    }
  }

  test("a system message inside the conversation") {
    val r = request("Hi").withMessages(
      Seq(Message.user("Hi"), Message.system("Reply in French only."))
    )
    both(r)(_.stopReason shouldBe Some(StopReason.EndTurn))
  }

  test("compaction") {
    requireKey()
    // Just above the smallest trigger, 50,000 tokens
    val log = (1 to 5200).map(i => s"Item ${i} costs ${i * 7} yen.").mkString(" ")
    val r   = request(s"${log}\nHow much is item 3?", maxTokens = 4096).withExtra(
      "context_management",
      json(
        """{"edits":[{"type":"compact_20260112","trigger":{"type":"input_tokens","value":50000}}]}"""
      )
    )
    both(r, Seq("compact-2026-01-12")) { m =>
      m.content.headOption.map(_.blockType) shouldBe Some("compaction")
      m.content.head shouldMatch { case ContentBlock.Unknown(raw) =>
        JsonObj(raw).strOrEmpty("content").nonEmpty shouldBe true
      }
    }
  }

  test("prompt caching reports written and read tokens") {
    requireKey()
    // A prefix that no other run has cached, above the minimum cacheable length
    val prefix =
      s"Run ${wvlet.uni.util.UUIDv4.newUUID()}. " +
        (1 to 1500).map(i => s"Item ${i} costs ${i * 7} yen.").mkString(" ")
    val r = request("How much is item 3?").copy(system =
      Seq(ContentBlock.Text(prefix, cacheControl = Some(CacheControl.ephemeral)))
    )
    plain(r).flatMap { first =>
      first.usage.cacheCreationInputTokens.exists(_ > 0) shouldBe true
      streamed(r).map { second =>
        second.usage.cacheReadInputTokens shouldBe first.usage.cacheCreationInputTokens
        AnthropicConverter.toLlmUsage(second.usage).cacheReadTokens > 0 shouldBe true
      }
    }
  }

  test("structured output") {
    val format = json("""{"effort":"low","format":{"type":"json_schema","schema":{"type":"object",
        |"properties":{"city":{"type":"string"},"population":{"type":"integer"}},
        |"required":["city","population"],"additionalProperties":false}}}""".stripMargin)
    both(request("Give the population of Tokyo.").withExtra("output_config", format)) { m =>
      val o = JsonObj(json(m.text))
      o.str("city") shouldContain "Tokyo"
      o.get[Long]("population") > 0 shouldBe true
    }
  }

  test("stop reasons") {
    val count = request("Count from 1 to 200, separated by spaces.", maxTokens = 60).withThinking(
      ThinkingConfig.disabled
    )
    both(count)(_.stopReason shouldBe Some(StopReason.MaxTokens)).zip(
      both(count.withMaxTokens(500).withStopSequences(Seq(" 7 "))) { m =>
        m.stopReason shouldBe Some(StopReason.StopSequence)
        m.stopSequence shouldBe Some(" 7 ")
      }
    )
  }

  test("countTokens") {
    requireKey()
    val r = request("Hello")
      .withSystem("Be brief.")
      .withTools(Seq(weather))
      .withTemperature(1.0)
      .withStopSequences(Seq("END"))
    newClient(RecordingHttpClient(http))
      .countTokens(r)
      .transform {
        case Success(c) =>
          c.inputTokens > 0 shouldBe true
        case Failure(e: LlmApiException) if e.statusCode == 404 =>
          skip("This endpoint has no count_tokens")
        case Failure(e) =>
          throw e
      }
  }

  private def failureOf[A](rx: Rx[A]): Rx[LlmApiException] = rx
    .lastOption
    .toRx
    .transform {
      case Failure(e: LlmApiException) =>
        e
      case Failure(e) =>
        throw e
      case Success(_) =>
        fail("The call should have failed")
    }

  test("error replies") {
    requireKey()
    def errors(r: MessagesRequest, key: Option[String] = None, url: String = baseUrl) =
      val c = newClient(RecordingHttpClient(http), key, url)
      failureOf(c.messages(r)).zip(failureOf(c.stream(r))).map((a, b) => Seq(a, b))
    val hi = request("hi")
    errors(hi.withMessages(Nil))
      .zip(errors(hi, key = Some("invalid")), errors(hi, url = s"${baseUrl}/no-such-path"))
      .map { (badRequest, unauthorized, notFound) =>
        debug((badRequest ++ unauthorized ++ notFound).map(_.getMessage).mkString("\n"))
        badRequest.map(_.statusCode) shouldBe Seq(400, 400)
        badRequest.map(_.errorType) shouldBe Seq.fill(2)(Some(ErrorDetail.InvalidRequest))
        unauthorized.map(_.statusCode) shouldBe Seq(401, 401)
        notFound.map(_.statusCode) shouldBe Seq(404, 404)
        (badRequest ++ unauthorized ++ notFound).foreach { e =>
          e.isRetryable shouldBe false
          // Readable even when the body is empty
          e.getMessage.split(":", 2)(1).trim.nonEmpty shouldBe true
        }
      }
  }

end AnthropicLiveTest
