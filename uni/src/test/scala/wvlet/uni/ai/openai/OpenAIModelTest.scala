package wvlet.uni.ai.openai

import wvlet.uni.ai.JsonCodec
import wvlet.uni.ai.TestJson
import wvlet.uni.http.ServerSentEventParser
import wvlet.uni.json.JSON
import wvlet.uni.test.UniTest

/**
  * Decode payloads shaped like the documented examples, and check that encoding them again gives
  * the same JSON, unknown fields and block types included.
  */
class OpenAIModelTest extends UniTest:

  private def sameJson(a: String, b: String): Unit = TestJson.parse(a) shouldBe TestJson.parse(b)

  private def roundTrip[A](json: String)(using c: JsonCodec[A]): A =
    val a = c.fromJson(json)
    sameJson(c.toJson(a), json)
    a

  test("OpenAI Responses request and response round-trip") {
    val req = roundTrip[ResponsesRequest]("""{"model":"gpt-5.1","input":[
        | {"type":"message","role":"user","content":[{"type":"input_text","text":"hi"},{"type":"input_image","image_url":"https://example.com/a.png","detail":"auto"}]},
        | {"type":"function_call","id":"fc_1","call_id":"call_1","name":"f","arguments":"{\"a\":1}"},
        | {"type":"function_call_output","call_id":"call_1","output":"ok"},
        | {"type":"reasoning","id":"rs_1","summary":[{"type":"summary_text","text":"thought"}],"encrypted_content":"gAAA"},
        | {"type":"item_reference","id":"msg_9"}
        |],
        |"tools":[{"type":"function","name":"f","parameters":{"type":"object"},"strict":true},{"type":"web_search"}],
        |"reasoning":{"effort":"medium","summary":"auto"},"store":false,"include":["reasoning.encrypted_content"],
        |"text":{"verbosity":"low"}}""".stripMargin)
    req.input.last shouldMatch { case Item.Unknown(_) =>
    }
    req.extra.keySet shouldBe Set("text")

    val res = roundTrip[Response]("""{"id":"resp_1","object":"response","created_at":1700000000,"status":"completed","model":"gpt-5.1",
        |"output":[
        | {"type":"reasoning","id":"rs_1","summary":[]},
        | {"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"Hello","annotations":[]}]}
        |],
        |"usage":{"input_tokens":10,"input_tokens_details":{"cached_tokens":4},"output_tokens":20,"output_tokens_details":{"reasoning_tokens":12},"total_tokens":30},
        |"incomplete_details":null,"error":null,"instructions":null,"tools":[]}""".stripMargin)
    res.outputText shouldBe "Hello"
    res.usage.flatMap(_.cachedTokens) shouldBe Some(4L)
  }

  test("OpenAI Responses input given as a string decodes to a user message") {
    val r = JsonCodec[ResponsesRequest].fromJson("""{"model":"m","input":"hello"}""")
    r.input shouldBe Seq(Item.user("hello"))
  }

  test("OpenAI Responses stream events round-trip") {
    val lines = Seq(
      """{"type":"response.created","sequence_number":0,"response":{"id":"resp_1","object":"response","created_at":1,"status":"in_progress","model":"gpt-5.1","output":[],"incomplete_details":null,"error":null}}""",
      """{"type":"response.output_item.added","sequence_number":1,"output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"f","arguments":"","status":"in_progress"}}""",
      """{"type":"response.function_call_arguments.delta","sequence_number":2,"item_id":"fc_1","output_index":0,"delta":"{\"a\":"}""",
      """{"type":"response.function_call_arguments.done","sequence_number":3,"item_id":"fc_1","output_index":0,"arguments":"{\"a\":1}"}""",
      """{"type":"response.output_text.delta","sequence_number":4,"item_id":"msg_1","output_index":1,"content_index":0,"delta":"Hi"}""",
      """{"type":"response.reasoning_summary_text.delta","sequence_number":5,"item_id":"rs_1","output_index":2,"summary_index":1,"delta":"x"}""",
      """{"type":"response.web_search_call.searching","sequence_number":6,"output_index":3,"item_id":"ws_1"}""",
      """{"type":"error","sequence_number":7,"code":"server_error","message":"boom","param":null}"""
    )
    val events = lines.map(JsonCodec[ResponseStreamEvent].fromJson)
    events(2) shouldBe
      ResponseStreamEvent.TextDelta(
        ResponseStreamEvent.FunctionArgumentsDelta,
        "fc_1",
        0,
        0,
        "{\"a\":",
        2
      )
    events(6) shouldBe
      ResponseStreamEvent.ToolCallProgress("response.web_search_call.searching", "ws_1", 3, 6)
    events
      .zip(lines)
      .take(7)
      .foreach { (e, l) =>
        sameJson(JsonCodec[ResponseStreamEvent].toJson(e), l)
      }
  }

  test("OpenAI built-in tool stream events round-trip") {
    import ResponseStreamEvent as E
    def event(tpe: String, fields: String): ResponseStreamEvent = roundTrip[ResponseStreamEvent](
      s"""{"type":"${tpe}","sequence_number":3,"item_id":"i1","output_index":2${fields}}"""
    )
    for (tool, status) <- Seq(
        "web_search_call"       -> "searching",
        "file_search_call"      -> "completed",
        "code_interpreter_call" -> "interpreting",
        "image_generation_call" -> "generating",
        "mcp_call"              -> "failed",
        "mcp_list_tools"        -> "in_progress"
      )
    do
      event(s"response.${tool}.${status}", "") shouldMatch { case p: E.ToolCallProgress =>
        p.tool shouldBe tool
        p.status shouldBe status
        p.itemId shouldBe "i1"
      }
    for (tpe, key) <- Seq(
        "code_interpreter_call_code" -> "code",
        "mcp_call_arguments"         -> "arguments",
        "custom_tool_call_input"     -> "input"
      )
    do
      event(s"response.${tpe}.delta", ""","delta":"ab"""") shouldBe
        E.TextDelta(s"response.${tpe}.delta", "i1", 2, 0, "ab", 3)
      event(s"response.${tpe}.done", s""","${key}":"abc"""") shouldBe
        E.TextDone(s"response.${tpe}.done", "i1", 2, 0, "abc", 3)
    event(
      "response.image_generation_call.partial_image",
      ""","partial_image_index":1,"partial_image_b64":"aGk=","output_format":"png""""
    ) shouldBe E.PartialImage("i1", 2, 1, "aGk=", outputFormat = Some("png"), sequenceNumber = 3)
    event(
      "response.output_text.annotation.added",
      ""","content_index":0,"annotation_index":1,"annotation":{"type":"url_citation","url":"https://a.test"}"""
    ) shouldMatch { case a: E.AnnotationAdded =>
      a.annotationIndex shouldBe 1
    }
    // A status added later is kept as it is
    event("response.web_search_call.paused", "") shouldMatch { case _: E.Unknown =>
    }
  }

  test("fields of a Responses reply that Uni does not model survive a round trip") {
    val res = roundTrip[Response]("""{"id":"resp_1","object":"response","created_at":1,"completed_at":2,"status":"completed","model":"gpt-6-luna",
        |"output":[
        | {"type":"reasoning","id":"rs_1","summary":[{"type":"summary_text","text":"s","x":1}],"content":[{"type":"reasoning_text","text":"r"}],"encrypted_content":"enc-1","x":1},
        | {"type":"message","id":"msg_1","role":"assistant","status":"completed","phase":"commentary","x":1,"content":[
        |  {"type":"output_text","text":"Hi","annotations":[],"logprobs":[{"token":"Hi","logprob":-0.5,"bytes":[72,105],"top_logprobs":[]}]},
        |  {"type":"refusal","refusal":"no","x":1}]},
        | {"type":"function_call","id":"fc_1","call_id":"call_1","name":"f","arguments":"{}","status":"completed","namespace":"n","caller":{"type":"direct"}}
        |],
        |"reasoning":{"context":"all_turns","effort":"medium","mode":"standard","summary":null},
        |"usage":{"input_tokens":10,"input_tokens_details":{"cached_tokens":4,"cache_write_tokens":3,"cache_write_tokens_details":{"ttl_30m_tokens":3}},
        | "output_tokens":20,"output_tokens_details":{"reasoning_tokens":12,"x":1},"total_tokens":30,"x":1},
        |"incomplete_details":null,"error":null}""".stripMargin)
    res
      .output
      .collect { case m: Item.Message =>
        m.phase
      } shouldBe Seq(Some("commentary"))
    res.usage.flatMap(_.cacheWriteTokens) shouldBe Some(3L)
    ResponsesConverter.toLlmUsage(res.usage.get).cacheWriteTokens shouldBe 3L

    // The output goes back as the input of the next turn
    val next = JsonCodec[ResponsesRequest].toJson(ResponsesRequest("m", res.output))
    JsonCodec[ResponsesRequest].fromJson(next).input shouldBe res.output
    next shouldContain "\"phase\":\"commentary\""
  }

  test("fields of a Responses request that Uni does not model survive a round trip") {
    val req = roundTrip[ResponsesRequest]("""{"model":"gpt-6-luna","input":[
        | {"type":"message","role":"user","content":[
        |  {"type":"input_text","text":"hi","prompt_cache_breakpoint":{"mode":"explicit"}},
        |  {"type":"input_image","file_id":"file_1","prompt_cache_breakpoint":{"mode":"explicit"}},
        |  {"type":"input_file","file_id":"file_2","detail":"low"}]},
        | {"type":"function_call_output","call_id":"call_1","output":"ok","caller":{"type":"direct"}}
        |],
        |"tools":[{"type":"function","name":"f","parameters":{"type":"object"},"strict":true,"output_schema":null,"defer_loading":true}],
        |"reasoning":{"effort":"medium","context":"all_turns","mode":"pro"}}""".stripMargin)
    req.reasoning.map(_.extra.keySet) shouldBe Some(Set("context", "mode"))
  }

  test("fields of Responses stream events that Uni does not model survive a round trip") {
    def event(json: String): ResponseStreamEvent = roundTrip[ResponseStreamEvent](json)
    event(
      """{"type":"response.output_text.delta","sequence_number":4,"item_id":"m1","output_index":1,"content_index":2,"delta":"Hi","logprobs":[],"obfuscation":"abc"}"""
    ).extra.keySet shouldBe Set("logprobs", "obfuscation")
    event(
      """{"type":"response.function_call_arguments.delta","sequence_number":4,"item_id":"f1","output_index":1,"delta":"{}","obfuscation":"abc"}"""
    )
    event(
      """{"type":"response.output_text.done","sequence_number":4,"item_id":"m1","output_index":1,"content_index":2,"text":"Hi","logprobs":[]}"""
    )
    event(
      """{"type":"response.reasoning_summary_part.done","sequence_number":4,"item_id":"r1","output_index":1,"summary_index":2,"part":{"type":"summary_text","text":"s"},"status":"incomplete"}"""
    )
    for (tpe, fields) <- Seq(
        "response.output_item.done" ->
          """"output_index":0,"item":{"type":"item_reference","id":"x"}""",
        "response.content_part.done" ->
          """"item_id":"m1","output_index":0,"content_index":0,"part":{"type":"refusal","refusal":"no"}""",
        "response.web_search_call.searching"           -> """"item_id":"w1","output_index":0""",
        "response.image_generation_call.partial_image" ->
          """"item_id":"i1","output_index":0,"partial_image_index":0,"partial_image_b64":"aGk=","size":"s","quality":"q","background":"b","output_format":"png"""",
        "response.output_text.annotation.added" ->
          """"item_id":"m1","output_index":0,"content_index":0,"annotation_index":0,"annotation":{}""",
        "response.completed" ->
          """"response":{"id":"r","object":"response","created_at":1,"status":"completed","model":"m","output":[],"incomplete_details":null,"error":null}"""
      )
    do
      event(s"""{"type":"${tpe}","sequence_number":3,${fields},"x":1}""").extra.keySet shouldBe
        Set("x")
  }

  test("an error event with flat fields or an error object") {
    import ResponseStreamEvent as E
    roundTrip[ResponseStreamEvent](
      """{"type":"error","sequence_number":7,"code":"server_error","message":"boom","x":1}"""
    ) shouldMatch { case E.Error(err, 7, false, _) =>
      err.message shouldBe "boom"
      err.code shouldBe Some("server_error")
    }
    roundTrip[ResponseStreamEvent](
      """{"type":"error","sequence_number":7,"error":{"type":"invalid_request_error","code":"invalid_value","message":"boom","param":"reasoning"}}"""
    ) shouldMatch { case E.Error(err, 7, true, _) =>
      err.message shouldBe "boom"
      err.code shouldBe Some("invalid_value")
      err.param shouldBe Some("reasoning")
    }
    roundTrip[ResponseStreamEvent](
      """{"type":"error","sequence_number":7,"error":{"code":"x","message":"boom","details":{"a":1}}}"""
    )
  }

  test("Chat Completions request, response, and chunks round-trip") {
    val req = roundTrip[ChatCompletionRequest](
      """{"model":"gpt-4.1","messages":[
        | {"role":"system","content":"be brief"},
        | {"role":"user","content":[{"type":"text","text":"what is this"},{"type":"image_url","image_url":{"url":"data:image/png;base64,iVBO"}}]},
        | {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"f","arguments":"{}"}}]},
        | {"role":"tool","tool_call_id":"call_1","content":"42"}
        |],
        |"tools":[{"type":"function","function":{"name":"f","parameters":{"type":"object"}}}],
        |"stream":true,"stream_options":{"include_usage":true},"response_format":{"type":"text"}}"""
        .stripMargin
    )
    req.includeUsage shouldBe Some(true)
    req.extra.keySet shouldBe Set("response_format")

    roundTrip[ChatCompletion]("""{"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"gpt-4.1",
        |"choices":[{"index":0,"message":{"role":"assistant","content":"Hi"},"finish_reason":"stop"}],
        |"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7,"prompt_tokens_details":{"cached_tokens":0}},
        |"system_fingerprint":"fp_1"}""".stripMargin).text shouldBe "Hi"

    val chunk = JsonCodec[ChatCompletionChunk].fromJson(
      """{"id":"c1","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"a\""}}]},"finish_reason":null}]}"""
    )
    chunk.choices.head.delta.toolCalls.head shouldBe
      ChatToolCallDelta(0, arguments = Some("{\"a\""))
  }

end OpenAIModelTest
