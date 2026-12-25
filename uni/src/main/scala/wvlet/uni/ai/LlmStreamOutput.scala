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
import wvlet.uni.ai.gemini.{GenerateContentResponse, Part}
import wvlet.uni.ai.openai.{ChatCompletionChunk, Item, ResponseStreamEvent}
import wvlet.uni.json.JSON.{JSONObject, JSONString}

/**
  * Whether a vendor's stream event carries new output: text, a refusal, reasoning, media, or a tool
  * call's name or arguments. The GenAI conventions call only such an event a chunk, so events with
  * only roles, ids, usage, signatures, or status don't count.
  */
private[ai] object LlmStreamOutput:
  // For types the vendor models keep as raw JSON
  private def hasText(raw: JSONObject, keys: String*): Boolean = keys.exists { k =>
    raw
      .get(k)
      .exists {
        case JSONString(s) =>
          s.nonEmpty
        case _ =>
          false
      }
  }

  def hasOutput(event: StreamEvent): Boolean =
    event match
      case StreamEvent.ContentBlockStart(_, block) =>
        block match
          case b: ContentBlock.Text =>
            b.text.nonEmpty
          case b: ContentBlock.Thinking =>
            b.thinking.nonEmpty
          case b: ContentBlock.RedactedThinking =>
            b.data.nonEmpty
          case b: ContentBlock.ToolUse =>
            b.name.nonEmpty
          case b: ContentBlock.ServerToolUse =>
            b.name.nonEmpty
          case b: ContentBlock.Unknown =>
            b.blockType.endsWith("tool_use") && hasText(b.raw, "name")
          case _ =>
            false
      case StreamEvent.ContentBlockDelta(_, delta) =>
        delta match
          case Delta.TextDelta(t) =>
            t.nonEmpty
          case Delta.InputJsonDelta(json) =>
            json.nonEmpty
          case Delta.ThinkingDelta(t) =>
            t.nonEmpty
          case _ =>
            false
      case _ =>
        false

  def hasOutput(event: ResponseStreamEvent): Boolean =
    event match
      case d: ResponseStreamEvent.TextDelta =>
        d.delta.nonEmpty
      case ResponseStreamEvent.OutputItem(_, _, item, _, _) =>
        item match
          case f: Item.FunctionCall =>
            f.name.nonEmpty
          case r: Item.Reasoning =>
            r.encryptedContent.exists(_.nonEmpty)
          case Item.Unknown(raw) =>
            // Custom and MCP tool calls, and generated images
            hasText(raw, "name", "input", "arguments", "result")
          case _ =>
            false
      case i: ResponseStreamEvent.PartialImage =>
        i.partialImageB64.nonEmpty
      case ResponseStreamEvent.Unknown(raw) =>
        // Deltas of types Uni doesn't know; status events have no such field
        hasText(raw, "delta")
      case _ =>
        false

  def hasOutput(chunk: ChatCompletionChunk): Boolean = chunk
    .choices
    .exists { c =>
      val d = c.delta
      Seq(d.content, d.reasoningContent, d.refusal).flatten.exists(_.nonEmpty) ||
      d.audio.exists(hasText(_, "data", "transcript")) ||
      d.toolCalls.exists(t => t.name.exists(_.nonEmpty) || t.arguments.exists(_.nonEmpty))
    }

  def hasOutput(chunk: GenerateContentResponse): Boolean = chunk
    .candidates
    .flatMap(_.content)
    .flatMap(_.parts)
    .exists {
      case t: Part.Text =>
        t.text.nonEmpty
      case f: Part.FunctionCall =>
        f.name.nonEmpty || f.partialArgs.nonEmpty
      case d: Part.InlineData =>
        d.data.nonEmpty
      case Part.Unknown(raw) =>
        raw
          .get("executableCode")
          .exists {
            case code: JSONObject =>
              hasText(code, "code")
            case _ =>
              false
          }
      case _ =>
        true
    }

end LlmStreamOutput
