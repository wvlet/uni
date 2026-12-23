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

import wvlet.uni.http.{HttpHeader, HttpMethod, Request, RequestAttributes, Response}
import wvlet.uni.http.{ServiceException, ServiceStatus}
import wvlet.uni.http.rpc.{RPCDispatcher, RPCRoute, RPCRouter}
import wvlet.uni.json.{JSON, JsonSchema}
import wvlet.uni.json.JSON.{JSONArray, JSONBoolean, JSONObject, JSONString, JSONValue}
import wvlet.uni.log.LogSupport
import wvlet.uni.ai.mcp.JsonRpc.JsonRpcRequest
import wvlet.uni.rx.Rx
import wvlet.uni.surface.description
import wvlet.uni.telemetry.{HistogramInstrument, OperationTrace, SpanKind, Telemetry}
import wvlet.uni.weaver.Weaver

import scala.util.control.NonFatal

/**
  * An MCP (Model Context Protocol) tool derived from a service method.
  */
case class MCPTool(
    name: String,
    description: Option[String],
    inputSchema: JSONObject,
    private[mcp] val route: RPCRoute,
    hints: Option[MCPToolHints] = None
)

/**
  * A cross-platform MCP server that exposes uni RPC service methods as MCP tools over the stdio
  * transport (JSON-RPC 2.0, newline-delimited).
  *
  * {{{
  * trait WeatherService:
  *   @description("Return the current temperature in Celsius for a city")
  *   def temperature(@description("City name") city: String): Double
  *
  * @main def start(): Unit =
  *   MCP.server
  *     .withName("weather")
  *     .withVersion("0.1.0")
  *     .withTools[WeatherService](WeatherServiceImpl())
  *     .serveStdio()
  * }}}
  *
  * Every public method of the trait becomes a tool named after the method. Tool descriptions come
  * from the [[wvlet.uni.surface.description]] annotation, and hints for agents (read-only,
  * consequential, untrusted content) from [[toolHints]]. Dispatch reuses the transport-neutral
  * [[wvlet.uni.http.rpc.RPCDispatcher]], so parameter decoding behaves exactly like uni RPC
  * (canonical-name matching, default values, `Option` handling, `Rx[A]` return types).
  *
  * On JVM and Scala Native, `serveStdio()` blocks until stdin reaches EOF. On Scala.js (Node.js) it
  * returns immediately and the server runs on the event loop.
  */
case class MCPServer(
    name: String = "uni-mcp",
    version: String = "0.1.0",
    routers: List[RPCRouter] = Nil,
    allowedOrigins: List[String] = Nil,
    telemetry: Telemetry = Telemetry.noop
) extends LogSupport:
  import MCPServer.Outcome

  def withName(name: String): MCPServer       = copy(name = name)
  def withVersion(version: String): MCPServer = copy(version = version)

  /**
    * Origins (e.g. "https://app.example.com") accepted by the HTTP transport in addition to
    * localhost. See [[httpHandler]].
    */
  def withAllowedOrigins(origins: String*): MCPServer = copy(allowedOrigins = origins.toList)

  /**
    * Trace each JSON-RPC message as a server span named after its method and tool (e.g.
    * `tools/call search`), and record `mcp.server.operation.duration`, on stdio and HTTP alike. The
    * caller's `params._meta.traceparent` is the parent, with a link to the current span (e.g. of
    * the HTTP request); without it the current span is the parent. Tool arguments and results are
    * never recorded.
    */
  def withTelemetry(telemetry: Telemetry): MCPServer = copy(telemetry = telemetry)
  def noTelemetry: MCPServer                         = copy(telemetry = Telemetry.noop)

  /**
    * Register every public method of service trait T as an MCP tool. Fails fast on tool-name
    * collisions, invalid tool names, and parameter/return types that cannot be encoded to JSON.
    */
  inline def withTools[T](impl: T): MCPServer = withRouter(RPCRouter.of[T](impl))

  /**
    * Register a pre-built RPC router's methods as MCP tools.
    */
  def withRouter(router: RPCRouter): MCPServer =
    val existing = routers.flatMap(_.routes).map(_.methodName).toSet
    router
      .routes
      .foreach { route =>
        MCPServer.validateRoute(route)
        if existing.contains(route.methodName) then
          throw IllegalArgumentException(
            s"Duplicate MCP tool name: '${route.methodName}'. Tool names are flat, so method " +
              "names must be unique across all registered services."
          )
      }
    copy(routers = routers :+ router)

  /**
    * All tools exposed by this server, sorted by name. Derived once per server instance.
    */
  lazy val tools: Seq[MCPTool] = routers
    .flatMap(router => router.routes.map(route => (router.instance, route)))
    .map { (instance, route) =>
      val method = route.codec.method
      MCPTool(
        name = route.methodName,
        description = description.value(method.findAnnotation("description")),
        inputSchema = JsonSchema.ofMethodArgs(
          route.codec.wireParameters,
          Some(instance),
          JsonSchema.Options(discriminatorFieldName =
            route.codec.weaverConfig.discriminatorFieldName
          )
        ),
        route = route,
        hints = method.findAnnotation("toolHints").map(MCPToolHints.of)
      )
    }
    .sortBy(_.name)

  /**
    * Handle a single incoming JSON-RPC message and return the response line to write, if any
    * (notifications produce no response). This is the transport-independent core, usable directly
    * in tests.
    */
  def handleMessage(line: String): Rx[Option[String]] = handleMessage(line, None)

  /**
    * [[handleMessage]] for a transport, reported as `network.transport` (`pipe`, `tcp`).
    *
    * @param attributes
    *   server-side attributes of the transport's request (e.g. the identity an authentication
    *   filter stored), passed to tools that take [[RequestAttributes]]
    */
  private[mcp] def handleMessage(
      line: String,
      transport: Option[String],
      attributes: RequestAttributes = RequestAttributes.empty
  ): Rx[Option[String]] =
    try
      val request = JsonRpc.parseRequest(line)
      if telemetry.isEnabled then
        traced(request, transport, attributes)
      else
        respond(request, attributes).map(_.map(_.json))
    catch
      case e: JsonRpc.JsonRpcParseException =>
        Rx.single(Some(JsonRpc.errorResponse(e.id, e.code, e.message)))

  private def respond(request: JsonRpcRequest, attributes: RequestAttributes): Rx[Option[Outcome]] =
    request.id match
      case None =>
        // Notifications (e.g. notifications/initialized) expect no response, even on error
        Rx.single(None)
      case Some(id) =>
        handleRequest(id, request, attributes).map(Some(_))

  private def traced(
      request: JsonRpcRequest,
      transport: Option[String],
      attributes: RequestAttributes
  ): Rx[Option[String]] =
    // Names come from the request, so keep metric attributes to known methods and tools
    val method =
      if MCPServer.KnownMethods.contains(request.method) then
        request.method
      else
        "_OTHER"
    val tool = Option
      .when(method == "tools/call")(MCPTelemetry.toolNameOf(request.params))
      .flatten
      .filter(toolsByName.contains)
    val caller  = MCPTelemetry.contextOf(request.params)
    val ambient = Telemetry.currentContext.filter(_.isValid)
    val trace   = OperationTrace(
      telemetry,
      telemetry.startSpan(
        MCPTelemetry.spanName(method, tool),
        SpanKind.Server,
        caller.orElse(ambient)
      ),
      HistogramInstrument.McpServerOperationDuration
    )
    if caller.isDefined then
      ambient.foreach(trace.span.addLink)
    MCPTelemetry.describe(trace, method, request.id, tool, transport)
    try
      // Current while a tool runs its synchronous part, so the tool's own calls nest under it
      val rx = Telemetry.withSpan(trace.span)(respond(request, attributes))
      trace.endWith(
        rx.map { outcome =>
          outcome.foreach { o =>
            o.errorCode.foreach(MCPTelemetry.recordErrorCode(trace, _))
            if o.toolError then
              MCPTelemetry.recordToolError(trace)
          }
          // One response per message: end before it is written
          trace.end()
          outcome.map(_.json)
        }
      )
    catch
      case NonFatal(e) =>
        trace.fail(e)
        throw e

  end traced

  // MCP reports tool failures to the model as isError results so it can correct its call, so the
  // message is part of the protocol here (and the stdio transport is local to the client).
  private lazy val dispatcher: RPCDispatcher = RPCDispatcher(routers*).withDetailedErrors(true)
  private lazy val toolsByName: Map[String, MCPTool] = tools.map(t => t.name -> t).toMap
  private val emptyObject: JSONObject                = JSONObject(Seq.empty)

  private def handleRequest(
      id: JSONValue,
      request: JsonRpcRequest,
      attributes: RequestAttributes
  ): Rx[Outcome] =
    try
      request.method match
        case "initialize" =>
          Rx.single(Outcome.result(id, initializeResult(request.params)))
        case "ping" =>
          Rx.single(Outcome.result(id, emptyObject))
        case "tools/list" =>
          Rx.single(Outcome.result(id, toolsListResult))
        case "tools/call" =>
          handleToolCall(id, request.params, attributes)
        case other =>
          Rx.single(Outcome.error(id, JsonRpc.MethodNotFound, s"Unknown method: ${other}"))
    catch
      case e: Exception =>
        warn(s"Unexpected error while handling '${request.method}'", e)
        Rx.single(Outcome.error(id, JsonRpc.InternalError, s"${e.getMessage}"))

  private def initializeResult(params: Option[JSONObject]): JSONObject =
    val requestedVersion = params
      .flatMap(_.get("protocolVersion"))
      .collect { case JSONString(v) =>
        v
      }
    val negotiated = requestedVersion
      .filter(MCPServer.SupportedProtocolVersions.contains)
      .getOrElse(MCPServer.LatestProtocolVersion)
    JSONObject(
      Seq(
        "protocolVersion" -> JSONString(negotiated),
        "capabilities"    -> JSONObject(Seq("tools" -> emptyObject)),
        "serverInfo"      ->
          JSONObject(Seq("name" -> JSONString(name), "version" -> JSONString(version)))
      )
    )

  private lazy val toolsListResult: JSONObject = JSONObject(
    Seq(
      "tools" ->
        JSONArray(
          tools
            .map { t =>
              val fields = Seq.newBuilder[(String, JSONValue)]
              fields += "name" -> JSONString(t.name)
              t.description.foreach(d => fields += "description" -> JSONString(d))
              fields += "inputSchema" -> t.inputSchema
              t.hints.foreach(h => fields += "annotations" -> h.toJSON)
              JSONObject(fields.result())
            }
            .toIndexedSeq
        )
    )
  )

  private def handleToolCall(
      id: JSONValue,
      params: Option[JSONObject],
      attributes: RequestAttributes
  ): Rx[Outcome] =
    val toolName = params
      .flatMap(_.get("name"))
      .collect { case JSONString(v) =>
        v
      }
    toolName.flatMap(toolsByName.get) match
      case None =>
        Rx.single(
          Outcome.error(
            id,
            JsonRpc.InvalidParams,
            s"Unknown tool: ${toolName.getOrElse("(missing 'name' parameter)")}"
          )
        )
      case Some(tool) =>
        val arguments = params
          .flatMap(_.get("arguments"))
          .collect { case o: JSONObject =>
            o
          }
          .getOrElse(emptyObject)
        // Wrap the MCP arguments in the RPC envelope and reuse the shared dispatcher, exactly
        // like the Electron IPC transport does
        val request = Request(HttpMethod.POST, tool.route.path)
          .withJsonContent(JSONObject(Seq("request" -> arguments)).toJSON)
          .withAttributes(attributes)
        dispatcher
          .dispatch(request)
          .map(response => toolCallResponse(id, response))
          .recover { case e =>
            Outcome.error(id, JsonRpc.InternalError, s"${e.getMessage}")
          }

  end handleToolCall

  private def toolCallResponse(id: JSONValue, response: Response): Outcome =
    val isSuccess = response
      .header(HttpHeader.XRPCStatus)
      .contains(ServiceStatus.SUCCESS_S0.code.toString)
    if isSuccess then
      val body = response.contentAsString.getOrElse("null")
      // A tool returning String is JSON-encoded as "..." by the RPC layer; unwrap it so MCP
      // clients receive the plain text rather than a quoted string
      val text =
        if body.startsWith("\"") then
          try
            JSON.parseAny(body) match
              case JSONString(v) =>
                v
              case _ =>
                body
          catch
            case _: Exception =>
              body
        else
          body
      Outcome.result(id, toolResult(text, isError = false))
    else
      val e = ServiceException.fromResponse(response)
      e.status match
        case ServiceStatus.INVALID_REQUEST_U1 | ServiceStatus.INVALID_ARGUMENT_U2 =>
          // Malformed arguments are protocol-level errors per the MCP spec
          Outcome.error(id, JsonRpc.InvalidParams, e.message)
        case _ =>
          // Tool execution failures are reported as results with isError = true
          Outcome.result(id, toolResult(e.message, isError = true), toolError = true)

  end toolCallResponse

  private def toolResult(text: String, isError: Boolean): JSONObject = JSONObject(
    Seq(
      "content" ->
        JSONArray(
          IndexedSeq(JSONObject(Seq("type" -> JSONString("text"), "text" -> JSONString(text))))
        ),
      "isError" -> JSONBoolean(isError)
    )
  )

  /**
    * Serve MCP over stdio: read newline-delimited JSON-RPC messages from stdin and write responses
    * to stdout. Logs go to stderr so they never corrupt the protocol stream. Blocks until stdin EOF
    * on JVM/Native; returns immediately (event-loop driven) on Scala.js.
    */
  def serveStdio(): Unit =
    // Force tool derivation before serving so invalid setups fail on startup
    val toolCount = toolsByName.size
    debug(s"Serving ${toolCount} MCP tool(s) over stdio")
    StdioTransport.serve(handleMessage(_, Some("pipe")))

  /**
    * MCP Streamable HTTP transport as an [[wvlet.uni.http.RxHttpHandler]]: mount it on any uni HTTP
    * server, e.g. `Http.server.withPort(8080).withRxHandler(mcp.httpHandler).start()` on any
    * platform. Each POSTed JSON-RPC message is answered with `application/json` (202 for
    * notifications); when an `Origin` header is present, only localhost origins plus
    * [[allowedOrigins]] are accepted.
    */
  def httpHandler: wvlet.uni.http.RxHttpHandler =
    // Force tool derivation so invalid setups fail when the handler is created, not per request
    val toolCount = toolsByName.size
    debug(s"Serving ${toolCount} MCP tool(s) over HTTP")
    MCPHttpHandler(this)

end MCPServer

object MCPServer:
  // The methods this server answers; others are traced as _OTHER
  private val KnownMethods = Set(
    "initialize",
    "ping",
    "tools/list",
    "tools/call",
    "notifications/initialized",
    "notifications/cancelled",
    "notifications/progress",
    "notifications/roots/list_changed"
  )

  /** A response line, with what telemetry reports about it. */
  private case class Outcome(
      json: String,
      errorCode: Option[Int] = None,
      toolError: Boolean = false
  )

  private object Outcome:
    def result(id: JSONValue, result: JSONValue, toolError: Boolean = false): Outcome = Outcome(
      JsonRpc.resultResponse(id, result),
      toolError = toolError
    )

    def error(id: JSONValue, code: Int, message: String): Outcome = Outcome(
      JsonRpc.errorResponse(id, code, message),
      Some(code)
    )

  val LatestProtocolVersion: String          = "2025-06-18"
  val SupportedProtocolVersions: Seq[String] = Seq("2025-06-18", "2025-03-26")

  // MCP tool names must be usable by any client; keep to a conservative charset
  private val ToolNamePattern = "[a-zA-Z0-9_-]{1,128}".r

  private def validateRoute(route: RPCRoute): Unit =
    val method = route.codec.method
    if !ToolNamePattern.matches(route.methodName) then
      throw IllegalArgumentException(
        s"Invalid MCP tool name: '${route.methodName}'. Tool names must match [a-zA-Z0-9_-]{1,128}"
      )
    route
      .codec
      .wireParameters
      .foreach { p =>
        if Weaver.fromSurfaceOpt(p.surface).isEmpty then
          throw IllegalArgumentException(
            s"Parameter '${p.name}' of tool '${route.methodName}' has unsupported type: " +
              s"${p.surface.fullName}"
          )
      }
    val returnType =
      val r = method.returnType
      if classOf[Rx[?]].isAssignableFrom(r.rawType) && r.typeArgs.nonEmpty then
        r.typeArgs.head
      else
        r
    if returnType.rawType != classOf[Unit] && Weaver.fromSurfaceOpt(returnType).isEmpty then
      throw IllegalArgumentException(
        s"Return type of tool '${route.methodName}' is unsupported: ${returnType.fullName}"
      )

end MCPServer
