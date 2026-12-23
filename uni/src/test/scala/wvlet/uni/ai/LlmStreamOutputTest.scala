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
package wvlet.uni.ai

import wvlet.uni.ai.anthropic.{ContentBlock, Delta, StreamEvent}
import wvlet.uni.ai.gemini.{Candidate, Content, GenerateContentResponse, Part}
import wvlet.uni.ai.openai.{
  ChatChunkChoice,
  ChatCompletionChunk,
  ChatDelta,
  ChatToolCallDelta,
  Item,
  ResponseStreamEvent
}
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.JSONObject
import wvlet.uni.test.UniTest

class LlmStreamOutputTest extends UniTest:
  import LlmStreamOutput.hasOutput

  private def parseObject(s: String): JSONObject = JsonObj(JSON.parse(s)).value

  test("Anthropic: text, thinking, and tool calls are output; starts and signatures aren't") {
    def start(b: ContentBlock) = hasOutput(StreamEvent.ContentBlockStart(0, b))
    def delta(d: Delta)        = hasOutput(StreamEvent.ContentBlockDelta(0, d))
    start(ContentBlock.Text("")) shouldBe false
    start(ContentBlock.ToolUse("t1", "search")) shouldBe true
    start(ContentBlock.RedactedThinking("abc")) shouldBe true
    delta(Delta.TextDelta("a")) shouldBe true
    delta(Delta.TextDelta("")) shouldBe false
    delta(Delta.ThinkingDelta("a")) shouldBe true
    delta(Delta.InputJsonDelta("{")) shouldBe true
    delta(Delta.SignatureDelta("s")) shouldBe false
    start(ContentBlock.Unknown(parseObject("""{"type":"mcp_tool_use","name":"search"}"""))) shouldBe
      true
    start(ContentBlock.Unknown(parseObject("""{"type":"mcp_tool_result","name":"x"}"""))) shouldBe
      false
    hasOutput(StreamEvent.Ping) shouldBe false
    hasOutput(StreamEvent.MessageStop) shouldBe false
  }

  test("OpenAI: deltas and function calls are output; roles and empty chunks aren't") {
    val E = ResponseStreamEvent
    hasOutput(E.TextDelta(E.OutputTextDelta, "m", 0, 0, "a")) shouldBe true
    hasOutput(E.TextDelta(E.OutputTextDelta, "m", 0, 0, "")) shouldBe false
    hasOutput(
      E.OutputItem("response.output_item.added", 0, Item.FunctionCall("c", "search", ""))
    ) shouldBe true
    hasOutput(
      E.OutputItem("response.output_item.added", 0, Item.Message("assistant", Nil))
    ) shouldBe false

    def event(json: String) = hasOutput(
      ResponseStreamEvent.fromServerSentEvent(wvlet.uni.http.ServerSentEvent(data = json))
    )
    event(
      """{"type":"response.output_item.added","output_index":0,"item":{"type":"custom_tool_call","name":"run","input":""}}"""
    ) shouldBe true
    event(
      """{"type":"response.output_item.added","output_index":0,"item":{"type":"web_search_call","id":"w"}}"""
    ) shouldBe false
    event("""{"type":"response.custom_tool_call_input.delta","delta":"a"}""") shouldBe true
    event(
      """{"type":"response.image_generation_call.partial_image","partial_image_b64":"aA=="}"""
    ) shouldBe true
    event("""{"type":"response.web_search_call.searching","item_id":"w"}""") shouldBe false

    def chunk(d: ChatDelta) = hasOutput(ChatCompletionChunk("c", "m", Seq(ChatChunkChoice(0, d))))
    chunk(ChatDelta(role = Some("assistant"), content = Some(""))) shouldBe false
    chunk(ChatDelta(content = Some("a"))) shouldBe true
    chunk(ChatDelta(refusal = Some("no"))) shouldBe true
    chunk(ChatDelta(toolCalls = Seq(ChatToolCallDelta(0, name = Some("search"))))) shouldBe true
    chunk(ChatDelta(toolCalls = Seq(ChatToolCallDelta(0, id = Some("c1"))))) shouldBe false
    hasOutput(ChatCompletionChunk("c", "m")) shouldBe false
    def audio(json: String) = chunk(ChatDelta(audio = Some(parseObject(json))))
    audio("""{"id":"a1"}""") shouldBe false
    audio("""{"id":"a1","transcript":"hi"}""") shouldBe true
  }

  test("Gemini: parts with content are output; signatures and usage aren't") {
    def chunk(p: Part*) = hasOutput(
      GenerateContentResponse(candidates = Seq(Candidate(Some(Content(Some("model"), p)))))
    )
    chunk(Part.Text("a")) shouldBe true
    chunk(Part.Text("a", thought = Some(true))) shouldBe true
    chunk(Part.Text("", thoughtSignature = Some("s"))) shouldBe false
    chunk(Part.FunctionCall("search")) shouldBe true
    chunk(Part.FunctionCall("")) shouldBe false
    chunk(Part.InlineData("image/png", "")) shouldBe false
    chunk(Part.Unknown(parseObject("""{"executableCode":{"code":"1+1"}}"""))) shouldBe true
    chunk(Part.Unknown(parseObject("""{"videoMetadata":{}}"""))) shouldBe false
    chunk() shouldBe false
  }

end LlmStreamOutputTest
