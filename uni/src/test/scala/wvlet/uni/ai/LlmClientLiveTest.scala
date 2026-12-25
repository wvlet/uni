package wvlet.uni.ai

import wvlet.uni.ai.anthropic as an
import wvlet.uni.ai.openai as oa
import wvlet.uni.http.Http
import wvlet.uni.http.HttpAsyncClient
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx
import wvlet.uni.telemetry.SpanExporter
import wvlet.uni.telemetry.Telemetry
import wvlet.uni.test.UniTest

/**
  * Runs agent loops against live APIs through the vendor-neutral [[LlmClient]] and the converters.
  * Uses the settings of `AnthropicLiveTest` (`UNI_ANTHROPIC_TEST_*`) and `OpenAIResponsesLiveTest`
  * (`UNI_OPENAI_TEST_*`); a test is skipped when an API it calls has none.
  *
  * Failure messages name shapes and JSON paths, never the content of a reply.
  */
class LlmClientLiveTest extends UniTest:
  import LlmClientLiveTest.*

  private val anthropicEnv = LiveTestEnv("UNI_ANTHROPIC_TEST")
  private val openaiEnv    = LiveTestEnv("UNI_OPENAI_TEST")
  private val claude       = anthropicEnv.get("MODEL").getOrElse("claude-haiku-5-5")
  private val gpt          = openaiEnv.list("MODELS").headOption.getOrElse("gpt-6-luna")

  private lazy val http = LlmHttp.newClient

  override protected def afterAll: Unit =
    if anthropicEnv.apiKey.isDefined || openaiEnv.get("BASE_URL").isDefined then
      http.close()

  private def anthropicClient(http: HttpAsyncClient = http): an.AnthropicClient =
    val key = anthropicEnv
      .apiKey
      .getOrElse(skip("Set UNI_ANTHROPIC_TEST_API_KEY(_FILE) to call a live Messages API"))
    val url = anthropicEnv.get("BASE_URL").getOrElse("https://api.anthropic.com")
    an.AnthropicClient(an.AnthropicConfig(an.AnthropicHost.Direct(key, url)), http)

  private def openaiClient(http: HttpAsyncClient = http): oa.OpenAIClient =
    val url = openaiEnv
      .get("BASE_URL")
      .getOrElse(skip("Set UNI_OPENAI_TEST_BASE_URL to call a live Responses API"))
    oa.OpenAIClient(oa.OpenAIConfig(openaiEnv.apiKey, url), http)

  private def clients: Seq[(String, () => LlmClient, String)] =
    (claude +: anthropicEnv.list("OTHER_MODELS")).map(m =>
      ("Messages", () => anthropicClient(), m)
    ) :+ ("Responses", () => openaiClient(), gpt)

  private def generate(c: LlmClient, r: LlmRequest): Rx[LlmResponse] = c.generate(r)

  private def stream(c: LlmClient, r: LlmRequest): Rx[LlmResponse] =
    val acc = LlmStreamAccumulator()
    c.stream(r).tap(acc.add).lastOption.toRx.map(_ => acc.result)

  private def checkUsage(r: LlmResponse): Unit =
    (r.usage.inputTokens > 0) shouldBe true
    (r.usage.outputTokens > 0) shouldBe true
    (r.usage.reasoningTokens <= r.usage.outputTokens) shouldBe true

  private def checkToolCalls(r: LlmResponse): Unit =
    checkUsage(r)
    r.finishReason.kind shouldBe FinishReason.Kind.ToolCalls
    r.toolCalls.map(_.name).distinct shouldBe Seq("get_weather")
    r.toolCalls.map(_.id).distinct.size shouldBe 2
    // An optional parameter the prompt does not mention stays out
    r.toolCalls.flatMap(t => JsonObj(t.input).fields.map(_._1)).distinct shouldBe Seq("city")

  private def checkFinal(r: LlmResponse): Unit =
    checkUsage(r)
    r.finishReason.kind shouldBe FinishReason.Kind.Stop
    r.text.nonEmpty shouldBe true

  /** Two turns, where the second sends back the reasoning, the tool calls, and their results */
  private def agentLoop(
      send: LlmRequest => Rx[LlmResponse],
      model: String,
      next: Option[(LlmRequest => Rx[LlmResponse], String)] = None
  ): Rx[LlmResponse] =
    val first = agentRequest(model)
    send(first).flatMap { r =>
      checkToolCalls(r)
      val (sendNext, nextModel) = next.getOrElse((send, model))
      sendNext(first.withModel(nextModel).withMessages(first.messages ++ toolTurn(r.content))).map {
        last =>
          checkFinal(last)
          last
      }
    }

  clients.foreach { (api, newClient, model) =>
    test(s"${api} ${model}: agent loop") {
      val c = newClient()
      agentLoop(generate(c, _), model).zip(agentLoop(stream(c, _), model))
    }
  }

  test("a conversation moves between vendors in the middle of a tool call") {
    val a      = anthropicClient()
    val o      = openaiClient()
    val toGpt  = Some((stream(o, _: LlmRequest), gpt))
    val toGpts = (claude +: anthropicEnv.list("OTHER_MODELS")).map(m =>
      agentLoop(stream(a, _), m, toGpt)
    )
    toGpts.foldLeft(agentLoop(stream(o, _), gpt, Some((stream(a, _), claude))))((x, y) =>
      x.zip(y).map(_._1)
    )
  }

  private val messagesRequest = an
    .MessagesRequest(claude, 2000, Seq(an.Message.user(question)))
    .withSystem(system)
    .withThinking(an.ThinkingConfig.adaptive.withDisplay("summarized"))
    .withExtra("output_config", JSON.parseAny("""{"effort":"high"}"""))
    .withTools(
      Seq(an.Tool.Custom("get_weather", weatherSchema, Some("Get the weather of one city")))
    )

  /** Answer a Messages client with another client's stream, through the wire format */
  private def serveMessages(
      c: LlmClient,
      model: String,
      r: an.MessagesRequest
  ): Rx[an.MessagesResponse] =
    val received = JsonCodec[an.MessagesRequest].fromJson(JsonCodec[an.MessagesRequest].toJson(r))
    val encoder  = an.AnthropicConverter.StreamEncoder()
    val acc      = an.MessageAccumulator()
    c.stream(an.AnthropicConverter.toLlmRequest(received).withModel(model))
      .tap(p =>
        encoder
          .encode(p)
          .foreach { e =>
            val json = JsonCodec[an.StreamEvent].toJson(e)
            acc.add(JsonCodec[an.StreamEvent].fromJson(json))
          }
      )
      .lastOption
      .toRx
      .map(_ => acc.result)

  test("a Messages client is served by a Responses model") {
    val c = openaiClient()
    serveMessages(c, gpt, messagesRequest).flatMap { m =>
      m.stopReason shouldBe Some(an.StopReason.ToolUse)
      m.toolUses.size shouldBe 2
      (m.usage.outputTokens > 0) shouldBe true
      // Encrypted reasoning rides in a signature
      m.content
        .collect { case t: an.ContentBlock.Thinking =>
          LlmConvert.Carrier.isCarrier(t.signature)
        }
        .forall(identity) shouldBe true
      val results = m
        .toolUses
        .map(t => an.ContentBlock.ToolResult(t.id, Seq(an.ContentBlock.text("18 C, sunny"))))
      serveMessages(
        c,
        gpt,
        messagesRequest.withMessages(
          messagesRequest.messages ++
            Seq(an.Message(an.Role.Assistant, m.content), an.Message(an.Role.User, results))
        )
      ).map { last =>
        last.stopReason shouldBe Some(an.StopReason.EndTurn)
        last.text.nonEmpty shouldBe true
      }
    }
  }

  private val responsesRequest = oa
    .ResponsesRequest(gpt, Seq(oa.Item.user(question)))
    .withInstructions(system)
    .withMaxOutputTokens(2000)
    .withReasoning(oa.ReasoningConfig(Some("high"), Some("auto")))
    .withTools(
      Seq(
        oa.Tool
          .Function(
            "get_weather",
            Some(weatherSchema),
            Some("Get the weather of one city"),
            strict = Some(false)
          )
      )
    )

  /** Answer a Responses client with another client's stream, through the wire format */
  private def serveResponses(c: LlmClient, model: String, r: oa.ResponsesRequest): Rx[oa.Response] =
    val received = JsonCodec[oa.ResponsesRequest].fromJson(JsonCodec[oa.ResponsesRequest].toJson(r))
    val encoder  = oa.ResponsesConverter.StreamEncoder()
    var last: Option[oa.Response] = None
    c.stream(oa.ResponsesConverter.toLlmRequest(received).withModel(model))
      .tap(p =>
        encoder
          .encode(p)
          .foreach { e =>
            val json = JsonCodec[oa.ResponseStreamEvent].toJson(e)
            JsonCodec[oa.ResponseStreamEvent].fromJson(json) match
              case l: oa.ResponseStreamEvent.Lifecycle =>
                last = Some(l.response)
              case _ =>
          }
      )
      .lastOption
      .toRx
      .map(_ => last.get)

  private def servedByMessagesModels(check: String => Rx[Any]): Rx[Any] =
    (claude +: anthropicEnv.list("OTHER_MODELS")).map(check).reduce((x, y) => x.zip(y))

  test("a Responses client is served by Messages models") {
    val c = anthropicClient()
    servedByMessagesModels { model =>
      serveResponses(c, model, responsesRequest).flatMap { r =>
        r.status shouldBe oa.ResponseStatus.Completed
        r.functionCalls.size shouldBe 2
        r.usage.exists(_.outputTokens > 0) shouldBe true
        val results = r
          .functionCalls
          .map(f => oa.Item.FunctionCallOutput(f.callId, JSONString("18 C, sunny")))
        serveResponses(
          c,
          model,
          responsesRequest.withInput(responsesRequest.input ++ r.output ++ results)
        ).map { last =>
          last.status shouldBe oa.ResponseStatus.Completed
          last.functionCalls shouldBe Nil
          last.usage.exists(_.outputTokens > 0) shouldBe true
        }
      }
    }
  }

  test("telemetry records the usage of the reply") {
    def check(send: (LlmClient, LlmRequest) => Rx[LlmResponse], isClaude: Boolean): Rx[Unit] =
      val spans  = SpanExporter.inMemory()
      val traced = Http.client.noRetry.withTelemetry(Telemetry().withExporter(spans)).newAsyncClient
      val (client, model) =
        if isClaude then
          (anthropicClient(traced), claude)
        else
          (openaiClient(traced), gpt)
      // The span ends when the call completes, after its value
      send(client, agentRequest(model))
        .lastOption
        .toRx
        .map { last =>
          val recorded = spans
            .spans
            .find(_.attributes.contains("gen_ai.operation.name"))
            .map(_.attributes)
            .getOrElse(Map.empty)
          def tokens(name: String): Long =
            recorded.getOrElse(s"gen_ai.usage.${name}", 0L).toString.toLong
          LlmUsage(
            tokens("input_tokens"),
            tokens("output_tokens"),
            tokens("cache_read.input_tokens"),
            tokens("cache_write.input_tokens"),
            tokens("reasoning.output_tokens")
          ) shouldBe last.get.usage
          traced.close()
        }
    val calls =
      for
        send     <- Seq(generate, stream)
        isClaude <- Seq(true, false)
      yield check(send, isClaude)
    calls.reduce((x, y) => x.zip(y).map(_._1))
  }

  test("an output schema applies across vendors") {
    val schema = JSON.parseAny(
      """{"type":"object","properties":{"answer":{"type":"integer"}},"required":["answer"],"additionalProperties":false}"""
    )
    def check(text: String): Unit =
      JsonObj(JSON.parseAny(text)).fields.map(_._1) shouldBe Seq("answer")
    val prompt  = "What is 6 times 7?"
    val neutral = LlmRequest(claude, Seq(LlmMessage.user(prompt)))
      .withMaxOutputTokens(1000)
      .withOutputSchema(LlmOutputSchema(schema))
    val messages = an
      .MessagesRequest(claude, 1000, Seq(an.Message.user(prompt)))
      .withExtra(
        "output_config",
        Json.obj(
          "format" ->
            Some(Json.obj(Json.field("type", "json_schema"), Json.field("schema", schema)))
        )
      )
    val a = anthropicClient()
    val o = openaiClient()
    a.generate(neutral)
      .map(r => check(r.text))
      .zip(o.generate(neutral.withModel(gpt)).map(r => check(r.text)))
      .zip(serveMessages(o, gpt, messages).map(m => check(m.text)))
  }

  test("every reasoning setting is accepted, and sampling settings do no harm") {
    val a       = anthropicClient()
    val o       = openaiClient()
    val request = LlmRequest(
      claude,
      Seq(LlmMessage.user("Is 91 prime? Answer in one word.")),
      topP = Some(0.9)
    ).withMaxOutputTokens(2000).withTemperature(0.5)
    val settings =
      Seq("none", "low", "medium", "high", "xhigh").map(e => ReasoningOptions(Some(e))) :+
        ReasoningOptions(budgetTokens = Some(1024), includeThoughts = false)
    val claudeCalls = (ReasoningOptions(Some("minimal")) +: settings).map(s =>
      a.generate(request.withReasoning(s)).map(checkFinal)
    )
    val gptCalls = settings.map(s =>
      o.generate(request.withModel(gpt).noTemperature().copy(topP = None).withReasoning(s))
        .map(checkFinal)
    )
    (claudeCalls ++ gptCalls).reduce((x, y) => x.zip(y).map(_._1))
  }

end LlmClientLiveTest

object LlmClientLiveTest:
  private val system   = "You are a weather assistant. Use the tool for every city, all at once."
  private val question = "Compare the weather in Tokyo and Oslo."

  private val weatherSchema = JSON.parseAny(
    """{"type":"object","properties":{"city":{"type":"string"},
      |"day":{"type":"string","description":"Only when the user names a day"}},"required":["city"]}"""
      .stripMargin
  )

  private def agentRequest(model: String): LlmRequest = LlmRequest(
    model,
    Seq(LlmMessage.user(question))
  ).withSystem(system)
    .withMaxOutputTokens(2000)
    .withReasoning(ReasoningOptions(effort = Some("high")))
    .withTools(
      Seq(LlmTool.Function("get_weather", weatherSchema, Some("Get the weather of one city")))
    )

  private def toolTurn(content: Seq[LlmPart]): Seq[LlmMessage] =
    val results = content.collect { case t: LlmPart.ToolCall =>
      LlmPart.ToolResult(t.id, Seq(LlmPart.Text("18 C, sunny")), Some(t.name))
    }
    Seq(LlmMessage(LlmRole.Assistant, content), LlmMessage(LlmRole.Tool, results))

end LlmClientLiveTest
