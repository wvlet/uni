---
description: Typed Scala models and clients for the Anthropic Messages, OpenAI Responses and Chat Completions, and Gemini (Google AI Studio and Vertex AI) APIs, including Claude and OpenAI models on Amazon Bedrock, streaming and non-streaming, with converters that let one vendor's request be served by another.
---

# LLM APIs

The `wvlet.uni.ai` packages of `uni` give Scala code typed requests, responses, and streaming events for the LLM APIs that
apps call most:

| Package | API | Hosts |
|---------|-----|-------|
| `wvlet.uni.ai.anthropic` | Messages (`/v1/messages`) | Anthropic API, Claude on Vertex AI, Claude on Bedrock via the Anthropic API |
| `wvlet.uni.ai.openai` | Responses (`/v1/responses`) and Chat Completions | OpenAI, OpenAI models on Bedrock, and OpenAI-compatible servers such as vLLM and Ollama |
| `wvlet.uni.ai.gemini` | `generateContent` and `streamGenerateContent` | Google AI Studio, Vertex AI |
| `wvlet.uni.ai` | A vendor-neutral model and converters | |

The types use Scala names, and their codecs write each vendor's exact JSON, such as `max_tokens`
and `type: "tool_use"`. Unknown block, item, and event types decode to an `Unknown` case that keeps
the raw JSON. Put request fields that the types don't model in `extra`.

Streams of the OpenAI Responses API include the progress and input of built-in tools
(`ToolCallProgress`, `PartialImage`, and `TextDelta` for code, MCP, and custom tool inputs). With
Gemini's `streamFunctionCallArguments`, each chunk has typed `partialArgs`.
`GenerateContentAccumulator` and `GeminiConverter.StreamDecoder` join them into whole function calls.

The packages run on the JVM, Scala.js, and Scala Native, and come with the `uni` artifact. See
[Installation](../guide/installation).

## Call a vendor API

Each vendor client returns an `Rx` of the response, or an `Rx` of stream events:

```scala
import wvlet.uni.ai.anthropic.*
import wvlet.uni.json.JSON
import wvlet.uni.rx.Rx

val claude = AnthropicClient(AnthropicConfig.fromEnv) // ANTHROPIC_API_KEY

val request = MessagesRequest(
  model = "claude-sonnet-5-6",
  maxTokens = 1024,
  messages = Seq(Message.user("Name three Scala build tools"))
).withSystem("Answer in one line.")

val reply: Rx[MessagesResponse] = claude.messages(request)
reply.map(r => println(r.text))

// Streaming: one StreamEvent per SSE event
val text: Rx[String] = claude.stream(request).flatMap(e => Rx.fromSeq(e.textDelta.toSeq))
```

`MessageAccumulator` folds the events into the final `MessagesResponse`.

To read a summary of Claude's thinking, set `display`. Send the thinking blocks of a reply back
unchanged with the tool results:

```scala
val thinking = request
  .withThinking(ThinkingConfig.adaptive.withDisplay("summarized"))
  .withExtra("output_config", JSON.parseAny("""{"effort":"high"}"""))
```

A type with an `extra` field keeps the JSON fields that Uni has no name for when it is decoded, and
encodes them again unchanged. Some nested Chat Completions and Gemini types have no `extra`, and drop
such fields.

The other vendors have the same pair of calls:

```scala
import wvlet.uni.ai.openai.*

val openai = OpenAIClient(OpenAIConfig.fromEnv) // OPENAI_API_KEY, OPENAI_BASE_URL

val res = openai.responses(ResponsesRequest("gpt-6-luna", Seq(Item.user("Hello"))))
val events: Rx[ResponseStreamEvent] = openai.streamResponses(
  ResponsesRequest("gpt-6-luna", Seq(Item.user("Hello")))
)

// Any OpenAI-compatible server
val local = OpenAIClient(OpenAIConfig(apiKey = None, baseUrl = "http://localhost:8000/v1"))
val chunks: Rx[ChatCompletionChunk] = local.streamChatCompletions(
  ChatCompletionRequest("Qwen/Qwen3-8B", Seq(ChatMessage.user("Hello")))
)
```

```scala
import wvlet.uni.ai.gemini.*

val gemini = GeminiClient(GeminiConfig.fromEnv) // GEMINI_API_KEY
val g      = gemini.generateContent(
  "gemini-3.5-flash-lite",
  GenerateContentRequest(Seq(Content.user("Hello")))
)

// Vertex AI with Application Default Credentials
val vertex = GeminiClient(GeminiConfig(GeminiHost.Vertex("my-project", "global")))
```

Amazon Bedrock serves Claude through the Anthropic Messages API and its OpenAI models through
the OpenAI API, both on `bedrock-runtime.<region>.amazonaws.com`. Use `AnthropicClient` or
`OpenAIClient` with a Bedrock host. Requests, streams, and converters are the same as on the
vendors' own APIs:

```scala reset
import wvlet.uni.ai.BedrockAuth
import wvlet.uni.ai.anthropic.*
import wvlet.uni.ai.openai.*

// AWS_BEARER_TOKEN_BEDROCK if set, else the default AWS credentials chain (SigV4)
val claude = AnthropicClient(AnthropicConfig(AnthropicHost.Bedrock("us-east-1")))
claude.stream(MessagesRequest("us.anthropic.claude-sonnet-5", 1024, Seq(Message.user("Hello"))))

val gpt = OpenAIClient(OpenAIConfig.bedrock("us-east-1"))
gpt.streamResponses(ResponsesRequest("us.openai.gpt-5.6-sol", Seq(Item.user("Hello"))))
```

For Claude on Vertex AI, use `AnthropicHost.Vertex(projectId, region)` with the same Anthropic
request. `countTokens` works on the Anthropic API and Vertex AI, but not on Bedrock.

A failed call ends the `Rx` with an `LlmApiException`. The exception has the HTTP status, the
vendor's error type, such as `overloaded_error` or `RESOURCE_EXHAUSTED`, and the body. The clients
don't retry, because a retried completion is billed twice. To retry where it is safe, use
[Retry](../control/retry).

To trace the calls, give a client an HTTP client with telemetry, and keep `noRetry`:
`AnthropicClient(config, Http.client.noRetry.withTelemetry(telemetry).newAsyncClient)`. Each call
then records an OpenTelemetry GenAI span and metrics. Prompts and completions are never recorded.
See [Telemetry](../http/telemetry#llm-spans).

## Convert between vendors

`wvlet.uni.ai` has a vendor-neutral model: `LlmRequest`, `LlmResponse`, and a stream of
`LlmStreamPart` values. Each vendor package has a converter to and from this model, so any vendor
can serve any other vendor's request. Every client also implements `LlmClient`, which takes an
`LlmRequest`:

```scala reset
import wvlet.uni.ai.*
import wvlet.uni.ai.anthropic.*
import wvlet.uni.ai.openai.{OpenAIClient, OpenAIConfig}
import wvlet.uni.rx.Rx

// A Claude Code request, served by an OpenAI model
def serveWithOpenAI(body: String, openai: OpenAIClient): Rx[StreamEvent] =
  val request = JsonCodec[MessagesRequest].fromJson(body)
  val neutral = AnthropicConverter.toLlmRequest(request).withModel("gpt-6-luna")
  val encoder = AnthropicConverter.StreamEncoder()
  openai
    .stream(neutral)
    .flatMap(part => Rx.fromSeq(encoder.encode(part)))
    .concat(Rx.fromSeq(encoder.finish()))
```

The encoder adds the event framing that Anthropic clients expect. Send the events with
`Response.eventStream(events.map(_.toServerSentEvent))` from a [REST server](../http/server).
For the other vendors, use `ResponsesConverter`, `ChatCompletionsConverter`, and
`GeminiConverter`. Each has a `StreamDecoder` and a `StreamEncoder`.

The converters map token usage, stop reasons, reasoning signatures, and tool ids between vendors.
`ReasoningOptions` becomes an effort for OpenAI and for Claude 4.6 and later, and a token budget for
Gemini and older Claude models. Claude 4.7 and
later reject `temperature`, `top_p`, and `top_k`, so these are not sent to them.
Blocks that only one vendor understands, such as server tool results, pass through as
`LlmPart.Raw` and `LlmTool.Provider`, and reach only the vendor they came from.

To get JSON that follows a schema, set `outputSchema`:

```scala
import wvlet.uni.json.JSON

val answer = LlmRequest("claude-opus-5-6", Seq(LlmMessage.user("What is 6 times 7?"))).withOutputSchema(
  LlmOutputSchema(
    JSON.parseAny(
      """{"type": "object", "properties": {"answer": {"type": "integer"}},
        | "required": ["answer"], "additionalProperties": false}""".stripMargin
    )
  )
)
```

Put options that only one vendor understands in `providerOptions`, keyed by vendor name. The
converter for that vendor merges them into the request body:

```scala
import wvlet.uni.json.JSON.JSONObject

val withOptions = LlmRequest("gpt-6-luna", Seq(LlmMessage.user("Hi"))).copy(
  providerOptions = ProviderMetadata.of(ProviderMetadata.OpenAI, Json.field("service_tier", "flex"))
)
```

## Serve an API

The types also describe what a server sends. To stream Anthropic events from a handler, map them to
SSE events:

```scala
import wvlet.uni.http.{Http, Request, Response}

def messagesHandler(openai: OpenAIClient)(req: Request): Rx[Response] =
  Rx.single(Response.eventStream(serveWithOpenAI(req.content.toContentString, openai).map(_.toServerSentEvent)))
```

Chat Completions streams end with `ChatCompletionChunk.done` (`data: [DONE]`).

Every model type has a `JsonCodec` with `toJson` and `fromJson`. To return the types from routers
and RPC handlers, use `codec.weaver`, which returns a [Weaver](../core/weaver).
