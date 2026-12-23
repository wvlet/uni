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
package wvlet.uni.ai.mcp

import wvlet.uni.json.JSON.{JSONBoolean, JSONObject}
import wvlet.uni.surface.Annotation

import scala.annotation.StaticAnnotation

/**
  * Tells AI agents how a tool behaves. Put it on a method of a service trait, next to
  * [[wvlet.uni.surface.description]]:
  *
  * {{{
  * trait MailService:
  *   @description("Read a message")
  *   @toolHints(readOnly = true, untrustedContent = true)
  *   def read(id: String): String
  * }}}
  *
  * [[MCPServer]] lists the hints in the tool's `annotations`. They are advice for the client, and
  * the server enforces nothing.
  *
  * @param readOnly
  *   the tool only reads (`readOnlyHint`)
  * @param consequential
  *   running the tool has effects that matter, such as sending or buying (`consequentialHint`, from
  *   WebMCP)
  * @param untrustedContent
  *   the result can hold text that others wrote, so the agent shouldn't follow instructions in it
  *   (`untrustedContentHint`, from WebMCP)
  */
class toolHints(
    val readOnly: Boolean = false,
    val consequential: Boolean = false,
    val untrustedContent: Boolean = false
) extends StaticAnnotation

/** The [[toolHints]] of a tool. */
case class MCPToolHints(readOnly: Boolean, consequential: Boolean, untrustedContent: Boolean):
  /** The tool's `annotations` object, as MCP and WebMCP clients read it. */
  def toJSON: JSONObject = JSONObject(
    Seq(
      "readOnlyHint"         -> JSONBoolean(readOnly),
      "consequentialHint"    -> JSONBoolean(consequential),
      "untrustedContentHint" -> JSONBoolean(untrustedContent)
    )
  )

object MCPToolHints:
  private[mcp] def of(a: Annotation): MCPToolHints =
    def flag(name: String): Boolean = a.getAs[Boolean](name).getOrElse(false)
    MCPToolHints(flag("readOnly"), flag("consequential"), flag("untrustedContent"))
