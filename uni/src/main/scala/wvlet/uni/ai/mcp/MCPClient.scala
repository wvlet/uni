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

import wvlet.uni.http.{
  HttpException,
  HttpHeader,
  HttpMaxRetryException,
  HttpSyncClient,
  Request,
  Response
}
import wvlet.uni.control.ErrorMessage
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.{
  JSONArray,
  JSONBoolean,
  JSONLong,
  JSONNull,
  JSONObject,
  JSONString,
  JSONValue
}
import wvlet.uni.log.LogSupport
import wvlet.uni.rx.Rx
import wvlet.uni.telemetry.{HistogramInstrument, OperationTrace, SpanKind, Telemetry}

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import scala.util.Failure
import scala.util.Success
import scala.util.control.NonFatal

/**
  * A content block returned by `tools/call` (MCP spec: `text` / `image`).
  */
enum MCPContent:
  /** Text content: plain tool output */
  case Text(text: String)

  /** Image content: base64-encoded binary data */
  case Image(data: String, mimeType: String)

/**
  * Metadata of a tool exposed by an MCP server (from `tools/list`).
  */
case class MCPToolInfo(name: String, description: Option[String], inputSchema: JSONObject)

/**
  * Result of a `tools/call`. `isError = true` is a tool execution failure reported as data, not
  * thrown (mirrors the server: protocol errors are exceptions, tool failures are results).
  */
case class MCPToolResult(
    content: Seq[MCPContent],
    isError: Boolean = false,
    structuredContent: Option[JSONObject] = None
)

/**
  * Information returned by the `initialize` handshake.
  */
case class MCPServerInfo(
    name: String,
    version: String,
    protocolVersion: String,
    capabilities: Seq[String]
)

/**
  * A failed MCP call.
  *
  * @param code
  *   a JSON-RPC error code (negative), the HTTP status of an error response (such as 401), or
  *   [[MCPClientException.NoResponse]] when the HTTP client got no usable response. For the last
  *   two, `getCause` is the error of the HTTP client.
  */
case class MCPClientException(code: Int, message: String) extends Exception(message)

object MCPClientException:
  /**
    * The code of a call that got no usable HTTP response, such as a refused connection, a timeout,
    * or a redirect loop
    */
  val NoResponse: Int = 0

/**
  * An MCP (Model Context Protocol) client over the Streamable HTTP transport.
  *
  * {{{
  * RxResource
  *   .fromAutoCloseable(MCP.client.withName("my-agent").connect("http://localhost:8080/mcp"))
  *   .use { client =>
  *     for tools <- client.listTools()
  *     yield
  *       // discover and call tools
  *       ???
  *   }
  * }}}
  *
  * Create clients with `MCP.client` ([[MCPClientConfig]]). `connect` performs the MCP handshake
  * (initialize + notifications/initialized); every call returns a [[wvlet.uni.rx.Rx]] that performs
  * a blocking HTTP POST when run (the sync channel works on all platforms and matches the blocking
  * stdio server). The client speaks the tools-only scope of MCP (matching [[MCPServer]]):
  * initialize, tools/list, tools/call, and ping. It is transport-agnostic apart from Streamable
  * HTTP; a stdio transport can be added later without touching the message layer.
  *
  * `Mcp-Session-Id` returned by the server on initialize is captured and echoed on subsequent
  * requests (session-less servers such as [[MCPServer]] do not issue one).
  */
class MCPClient private[mcp] (
    config: MCPClientConfig,
    httpClient: HttpSyncClient,
    serverUri: String
) extends LogSupport
    with AutoCloseable:

  private val nextId = new AtomicLong(1L)
  @volatile
  private var sessionId: Option[String] = None

  // The version agreed in initialize; MCP-Protocol-Version is sent only after negotiation
  @volatile
  private var protocolVersion: Option[String] = None

  private def sendMessage(message: String): Response =
    val request = Request
      .post(serverUri)
      .addHeader(HttpHeader.ContentType, "application/json")
      .addHeader(HttpHeader.Accept, MCPClient.AcceptHeader)
      .withJsonContent(message)
    val withVersion =
      protocolVersion.fold(request)(v => request.addHeader(MCPHttpHandler.ProtocolVersionHeader, v))
    debug(s"Sending MCP request to ${serverUri}: ${message}")
    try
      val response = httpClient.send(
        sessionId.fold(withVersion)(id => withVersion.addHeader(MCPClient.SessionIdHeader, id))
      )
      // The HTTP client returns a redirect that it doesn't follow, and a 304
      if !response.status.isSuccessful then
        throw HttpException.fromResponse(response)
      response
    catch
      // Retries are off, so the wrapper of a retryable error only adds "Reached max retry count 0/0"
      case e: HttpMaxRetryException =>
        throw httpFailure(e.getCause)
      case e @ (_: HttpException | _: IOException) =>
        throw httpFailure(e)

  /**
    * Parse a JSON-RPC response. HTTP 202 (notifications) yields None; JSON-RPC errors throw
    * [[MCPClientException]].
    */
  private def parseResult(response: Response, expectedId: JSONValue): Option[JSONValue] =
    if response.status.code == 202 then
      None
    else
      try
        val rpc = JsonRpc.parseResponse(response.contentAsString.getOrElse(""))
        if rpc.id != Some(expectedId) then
          throw MCPClientException(
            JsonRpc.InternalError,
            s"Response id mismatch: expected ${expectedId.toJSON}, got ${rpc
                .id
                .map(_.toJSON)
                .getOrElse("none")}"
          )
        rpc.error match
          case Some(e) =>
            throw MCPClientException(e.code, e.message)
          case None =>
            rpc.result
      catch
        case e: JsonRpc.JsonRpcParseException =>
          throw MCPClientException(e.code, e.message)

  /** Report an error status or a failed HTTP request as an [[MCPClientException]]. */
  private def httpFailure(e: Throwable): MCPClientException =
    val error =
      e match
        case h: HttpException if h.statusCode.isDefined =>
          val status = h.statusCode.get
          val body   = h.contentAsString.getOrElse("")
          MCPClientException(status, s"MCP server returned HTTP ${status}: ${body}")
        case _ =>
          MCPClientException(
            MCPClientException.NoResponse,
            s"No usable response from the MCP server: ${ErrorMessage.of(e)}"
          )
    error.initCause(e)
    error

  /**
    * Send a JSON-RPC request (with id) and return its result. Notifications (HTTP 202) yield None.
    */
  private def call(method: String, params: Option[JSONObject]): Rx[Option[JSONValue]] =
    val id     = JSONLong(nextId.getAndIncrement())
    val parent = Telemetry.currentContext
    Rx.single {
      traced(method, params, Some(id), parent) { p =>
        parseResult(sendMessage(JsonRpc.request(Some(id), method, p)), id)
      }
    }

  /**
    * Send a JSON-RPC notification (no id). The server answers 202 with no body.
    */
  private def notify(method: String, params: Option[JSONObject]): Rx[Unit] =
    val parent = Telemetry.currentContext
    Rx.single {
      traced(method, params, None, parent) { p =>
        sendMessage(JsonRpc.request(None, method, p))
        None
      }
      ()
    }

  private def telemetry: Telemetry = config.httpClientConfig.telemetry

  /**
    * Run one JSON-RPC exchange in a client span, a child of `parent` (the span current where the
    * call was made), and write the span's context into `params._meta` so the server joins the trace
    * on any transport. The span is current while the HTTP request runs, so the HTTP client span
    * nests under it. Without telemetry this is `send(params)`.
    */
  private def traced(
      method: String,
      params: Option[JSONObject],
      id: Option[JSONValue],
      parent: Option[wvlet.uni.telemetry.TraceContext]
  )(send: Option[JSONObject] => Option[JSONValue]): Option[JSONValue] =
    if !telemetry.isEnabled then
      send(params)
    else
      val tool  = Option.when(method == "tools/call")(MCPTelemetry.toolNameOf(params)).flatten
      val trace = OperationTrace(
        telemetry,
        telemetry.startSpan(MCPTelemetry.spanName(method, tool), SpanKind.Client, parent),
        HistogramInstrument.McpClientOperationDuration
      )
      MCPTelemetry.describe(trace, method, id, tool, Some("tcp"))
      trace.setServer(serverUri)
      protocolVersion.foreach(trace.setAttribute("mcp.protocol.version", _))
      val ctx = trace.span.context
      // Metrics only: no trace to propagate
      val withMeta =
        if telemetry.isTracingEnabled && ctx.isValid then
          Some(MCPTelemetry.withContext(params, ctx))
        else
          params
      try
        val result = Telemetry.withSpan(trace.span)(send(withMeta))
        result match
          case Some(o: JSONObject) if o.get("isError").contains(JSONBoolean(true)) =>
            MCPTelemetry.recordToolError(trace)
          case _ =>
            ()
        trace.end()
        result
      catch
        case e: MCPClientException if e.code < 0 =>
          // A JSON-RPC error code; positive codes are HTTP statuses
          MCPTelemetry.recordErrorCode(trace, e.code)
          trace.end()
          throw e
        case e: MCPClientException if e.code == MCPClientException.NoResponse =>
          trace.fail(e.getCause)
          throw e
        case e: MCPClientException =>
          trace.setError(e.code.toString)
          trace.end()
          throw e
        case NonFatal(e) =>
          trace.fail(e)
          throw e

  end traced

  /**
    * Perform the `initialize` handshake and return the server info. Captures `Mcp-Session-Id` if
    * the server issues one. Called by [[MCPClientConfig.connect]]; MCP allows only one initialize
    * per session, so this is not part of the public surface.
    */
  private[mcp] def initialize(): Rx[MCPServerInfo] =
    val params = JSONObject(
      Seq(
        "protocolVersion" -> JSONString(config.protocolVersion),
        "capabilities"    -> JSONObject(Seq.empty),
        "clientInfo"      ->
          JSONObject(
            Seq("name" -> JSONString(config.name), "version" -> JSONString(config.version))
          )
      )
    )
    val id     = JSONLong(nextId.getAndIncrement())
    val parent = Telemetry.currentContext
    Rx.single {
      val result =
        traced("initialize", Some(params), Some(id), parent) { p =>
          val response = sendMessage(JsonRpc.request(Some(id), "initialize", p))
          response.header(MCPClient.SessionIdHeader).foreach(s => sessionId = Some(s))
          parseResult(response, id)
        }
      val info = parseServerInfo(asObject(result.getOrElse(JSONNull())))
      protocolVersion = Some(info.protocolVersion)
      info
    }

  /**
    * Send `notifications/initialized` after a successful initialize (part of the MCP handshake).
    */
  private[mcp] def notifyInitialized(): Rx[Unit] = notify("notifications/initialized", None)

  /**
    * Keepalive: check that the server is still reachable.
    */
  def ping(): Rx[Unit] = call("ping", None).map(_ => ())

  /**
    * List all tools exposed by the server.
    */
  def listTools(): Rx[Seq[MCPToolInfo]] = call("tools/list", None).map {
    case Some(result) =>
      asObject(result).get("tools") match
        case Some(JSONArray(tools)) =>
          tools
            .toSeq
            .collect { case o: JSONObject =>
              parseToolInfo(o)
            }
        case _ =>
          throw MCPClientException(
            JsonRpc.InternalError,
            s"tools/list returned an unexpected response: ${result.toJSON}"
          )
    case None =>
      throw MCPClientException(JsonRpc.InternalError, "tools/list returned no result")
  }

  /**
    * Call a tool with the given arguments (passed through as-is). Tool execution failures are
    * returned as `MCPToolResult(isError = true)`; JSON-RPC and transport errors are thrown as
    * [[MCPClientException]].
    */
  def callTool(name: String, arguments: JSONObject): Rx[MCPToolResult] = call(
    "tools/call",
    Some(JSONObject(Seq("name" -> JSONString(name), "arguments" -> arguments)))
  ).map {
    case Some(result) =>
      parseToolCallResult(asObject(result))
    case None =>
      throw MCPClientException(JsonRpc.InternalError, "tools/call returned no result")
  }

  /**
    * Close the underlying HTTP client.
    */
  def close(): Unit = httpClient.close()

  private def asObject(v: JSONValue): JSONObject =
    v match
      case o: JSONObject =>
        o
      case _ =>
        throw MCPClientException(JsonRpc.InternalError, s"Expected a JSON object, got: ${v.toJSON}")

  private def parseToolInfo(obj: JSONObject): MCPToolInfo = MCPToolInfo(
    name = obj
      .get("name")
      .collect { case JSONString(v) =>
        v
      }
      .getOrElse(""),
    description = obj
      .get("description")
      .collect { case JSONString(v) =>
        v
      },
    inputSchema = obj
      .get("inputSchema")
      .collect { case o: JSONObject =>
        o
      }
      .getOrElse(JSONObject(Seq.empty))
  )

  private def parseToolCallResult(result: JSONObject): MCPToolResult = MCPToolResult(
    content = result
      .get("content")
      .collect { case JSONArray(items) =>
        items.toSeq.flatMap(parseContent)
      }
      .getOrElse(Seq.empty),
    isError = result
      .get("isError")
      .collect { case JSONBoolean(v) =>
        v
      }
      .getOrElse(false),
    structuredContent = result
      .get("structuredContent")
      .collect { case o: JSONObject =>
        o
      }
  )

  private def parseContent(v: JSONValue): Option[MCPContent] =
    v match
      case o: JSONObject =>
        o.get("type") match
          case Some(JSONString("text")) =>
            o.get("text")
              .collect { case JSONString(t) =>
                MCPContent.Text(t)
              }
          case Some(JSONString("image")) =>
            for
              data <- o
                .get("data")
                .collect { case JSONString(d) =>
                  d
                }
              mime <- o
                .get("mimeType")
                .collect { case JSONString(m) =>
                  m
                }
            yield MCPContent.Image(data, mime)
          case _ =>
            None
      case _ =>
        None

  private def parseServerInfo(result: JSONObject): MCPServerInfo =
    val serverInfo = result
      .get("serverInfo")
      .collect { case o: JSONObject =>
        o
      }
      .getOrElse(JSONObject(Seq.empty))
    MCPServerInfo(
      name = serverInfo
        .get("name")
        .collect { case JSONString(v) =>
          v
        }
        .getOrElse(""),
      version = serverInfo
        .get("version")
        .collect { case JSONString(v) =>
          v
        }
        .getOrElse(""),
      protocolVersion = result
        .get("protocolVersion")
        .collect { case JSONString(v) =>
          v
        }
        .getOrElse(config.protocolVersion),
      capabilities = result
        .get("capabilities")
        .collect { case o: JSONObject =>
          o.v.map(_._1)
        }
        .getOrElse(Seq.empty)
    )

  end parseServerInfo

end MCPClient

object MCPClient:
  private[mcp] val AcceptHeader: String    = "application/json, text/event-stream"
  private[mcp] val SessionIdHeader: String = "Mcp-Session-Id"

  /**
    * Open a client and perform the MCP handshake (initialize + notifications/initialized). A failed
    * handshake closes the client before the error propagates.
    */
  private[mcp] def connect(
      config: MCPClientConfig,
      httpClient: HttpSyncClient,
      serverUri: String
  ): Rx[MCPClient] =
    val client = MCPClient(config, httpClient, serverUri)
    client
      .initialize()
      .flatMap { _ =>
        client.notifyInitialized().map(_ => client)
      }
      .transform {
        case Success(c) =>
          c
        case Failure(e) =>
          // A failed handshake must not leak the HTTP client, even when the caller wraps
          // connect in RxResource (the resource is only released after a successful acquire).
          try
            client.close()
          catch
            case NonFatal(closeError) =>
              e.addSuppressed(closeError)
          throw e
      }

end MCPClient
