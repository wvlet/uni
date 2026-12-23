package wvlet.uni.ai.gemini

import wvlet.uni.ai.JsonCodec
import wvlet.uni.ai.JsonCodecException
import wvlet.uni.ai.LlmPart
import wvlet.uni.ai.LlmStreamAccumulator
import wvlet.uni.ai.LlmStreamPart
import wvlet.uni.ai.TestJson
import wvlet.uni.http.ServerSentEventParser
import wvlet.uni.json.JSON
import wvlet.uni.test.UniTest

/**
  * Decode payloads shaped like the documented examples, and check that encoding them again gives
  * the same JSON, unknown fields and block types included.
  */
class GeminiModelTest extends UniTest:

  private def sameJson(a: String, b: String): Unit = TestJson.parse(a) shouldBe TestJson.parse(b)

  private def roundTrip[A](json: String)(using c: JsonCodec[A]): A =
    val a = c.fromJson(json)
    sameJson(c.toJson(a), json)
    a

  test("Gemini response with a signed function call round-trips and accumulates") {
    val json =
      """{"candidates":[{"content":{"role":"model","parts":[
        | {"text":"Checking","thought":true},
        | {"functionCall":{"id":"fc-1","name":"get_weather","args":{"city":"Tokyo"}},"thoughtSignature":"c2ln"},
        | {"executableCode":{"language":"PYTHON","code":"print(1)"}}
        |]},"finishReason":"STOP","index":0,"safetyRatings":[]}],
        |"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":5,"totalTokenCount":25,"thoughtsTokenCount":10},
        |"modelVersion":"gemini-2.5-flash","responseId":"r1"}""".stripMargin
    val r = roundTrip[GenerateContentResponse](json)
    r.functionCalls.head.thoughtSignature shouldBe Some("c2ln")
    r.text shouldBe ""

    val acc = GenerateContentAccumulator()
    acc.add(
      JsonCodec[GenerateContentResponse].fromJson(
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"Hel"}]}}]}"""
      )
    )
    acc.add(
      JsonCodec[GenerateContentResponse].fromJson(
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"lo"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":1,"candidatesTokenCount":2,"totalTokenCount":3}}"""
      )
    )
    acc.result.text shouldBe "Hello"
    acc.result.candidates.head.finishReason shouldBe Some("STOP")
  }

  private def chunks(parts: String*): Seq[GenerateContentResponse] = parts.map(p =>
    roundTrip[GenerateContentResponse](
      s"""{"candidates":[{"content":{"role":"model","parts":[${p}]}}]}"""
    )
  )

  private val streamedCalls = Seq(
    """{"functionCall":{"id":"c1","name":"light","willContinue":true},"thoughtSignature":"c2ln"}""",
    """{"functionCall":{"partialArgs":[{"jsonPath":"$.room.name","stringValue":"living","willContinue":true}],"willContinue":true}}""",
    """{"functionCall":{"partialArgs":[{"jsonPath":"$.room.name","stringValue":" room"},{"jsonPath":"$.level","numberValue":50}],"willContinue":true}}""",
    """{"functionCall":{"partialArgs":[{"jsonPath":"$.tags[0]","stringValue":"a"},{"jsonPath":"$.tags[1]","stringValue":"b"},{"jsonPath":"$['is on']","boolValue":true},{"jsonPath":"$.timer","nullValue":null}],"willContinue":true}}""",
    """{"functionCall":{}}""",
    """{"functionCall":{"name":"whole","args":{"a":1}}}"""
  )

  private val lightArgs =
    """{"room":{"name":"living room"},"level":50,"tags":["a","b"],"is on":true,"timer":null}"""

  test("join the chunks of a Gemini function call with streamed arguments") {
    val acc = GenerateContentAccumulator()
    chunks(streamedCalls*).foreach(acc.add)
    val calls = acc.result.functionCalls
    calls.map(_.name) shouldBe Seq("light", "whole")
    calls.head.id shouldBe Some("c1")
    calls.head.thoughtSignature shouldBe Some("c2ln")
    sameJson(calls.head.args.toJSON, lightArgs)
    sameJson(calls.last.args.toJSON, """{"a":1}""")
  }

  test("convert a Gemini function call with streamed arguments to neutral parts") {
    val dec = GeminiConverter.StreamDecoder()
    val acc = LlmStreamAccumulator()
    (chunks(streamedCalls*).flatMap(dec.decode) ++ dec.finish()).foreach(acc.add)
    val calls = acc
      .result
      .content
      .collect { case c: LlmPart.ToolCall =>
        c
      }
    calls.map(_.name) shouldBe Seq("light", "whole")
    sameJson(calls.head.input.toJSON, lightArgs)

    // A call cut short must not run with a part of its arguments
    val cut = GeminiConverter.StreamDecoder()
    (chunks(streamedCalls.take(3)*).flatMap(cut.decode) ++ cut.finish()).exists {
      case _: LlmStreamPart.ToolInputEnd =>
        true
      case _ =>
        false
    } shouldBe false
  }

  test("reject partialArgs whose path Uni can't follow") {
    for path <- Seq("room", "$.", "$..a", "$[*]", "$['a", "$[-1]", "$.tags[5]") do
      val json =
        s"""{"functionCall":{"name":"f","partialArgs":[{"jsonPath":"${path}","numberValue":1}]}}"""
      intercept[JsonCodecException] {
        val acc = GenerateContentAccumulator()
        chunks(json).foreach(acc.add)
      }
  }

  test("Gemini request with tools and thinking config round-trips") {
    roundTrip[GenerateContentRequest]("""{"contents":[{"role":"user","parts":[{"text":"hi"},{"inlineData":{"mimeType":"image/png","data":"iVBO"}}]}],
        |"systemInstruction":{"parts":[{"text":"sys"}]},
        |"tools":[{"functionDeclarations":[{"name":"f","parametersJsonSchema":{"type":"object"}}]},{"googleSearch":{}}],
        |"toolConfig":{"functionCallingConfig":{"mode":"AUTO"}},
        |"generationConfig":{"maxOutputTokens":100,"thinkingConfig":{"thinkingBudget":512,"includeThoughts":true},"responseMimeType":"text/plain"},
        |"safetySettings":[]}""".stripMargin).tools(1).extra.keySet shouldBe Set("googleSearch")
  }

end GeminiModelTest
