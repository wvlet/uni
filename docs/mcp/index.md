# MCP Server

`wvlet.uni.ai.mcp` turns a Scala service trait into an [MCP (Model Context
Protocol)](https://modelcontextprotocol.io/) server. Every public method becomes
a tool that AI agents, such as Claude Code and Claude Desktop, can discover and call.
The server speaks JSON-RPC 2.0 over stdio or HTTP and runs on three platforms:

- **JVM.** Run it with `sbt run` or package a jar.
- **Scala Native.** Ship one self-contained binary that needs no JVM.
- **Scala.js.** Run it on Node.js.

You need no dependency other than `uni`.

## 1. Create a project

```scala sbt
// build.sbt
scalaVersion := "__SCALA_VERSION__"

libraryDependencies += "org.wvlet.uni" %% "uni" % "__UNI_VERSION__"
```

## 2. Define a service trait

Any trait works. Uni's [Weaver](/core/weaver) serializes method parameters and
return values, so primitives, `Option`, `Seq`, `Map`, and case classes work.
Scaladoc does not reach the client. Add `@description` annotations to describe
tools and parameters:

```scala
import wvlet.uni.surface.description

case class Forecast(city: String, temperature: Double, condition: String)

trait WeatherService:
  @description("Return the current weather forecast for a city")
  def forecast(
      @description("City name, e.g. Tokyo") city: String,
      @description("Temperature unit") unit: String = "celsius"
  ): Forecast

class WeatherServiceImpl extends WeatherService:
  def forecast(city: String, unit: String): Forecast = Forecast(city, 22.5, "sunny")
```

To tell the agent how a tool behaves, add `@toolHints`. The server lists the hints in the tool's
`annotations`:

```scala
import wvlet.uni.ai.mcp.toolHints
import wvlet.uni.surface.description

trait MailService:
  @description("Read a message")
  @toolHints(readOnly = true, untrustedContent = true)
  def read(id: String): String

  @description("Send a message")
  @toolHints(consequential = true)
  def send(to: String, body: String): Unit
```

- `readOnly` (`readOnlyHint`): the tool only reads.
- `consequential` (`consequentialHint`): running the tool has effects that matter.
- `untrustedContent` (`untrustedContentHint`): the result can hold text that others wrote, so the
  agent shouldn't follow instructions in it.

`readOnlyHint` is part of MCP. The other two come from WebMCP, and an MCP client may ignore them.
Hints are advice: the server doesn't enforce them.

## 3. Start the server

```scala
import wvlet.uni.ai.mcp.MCP

@main def start(): Unit = MCP.server
  .withName("weather")
  .withVersion("0.1.0")
  .withTools[WeatherService](WeatherServiceImpl())
  .serveStdio()
```

`serveStdio()` reads newline-delimited JSON-RPC messages from stdin and writes
responses to stdout. On the JVM and Scala Native, it blocks until the client
closes stdin. On Scala.js, it returns at once and the server runs on the Node.js
event loop.

::: tip Logs go to stderr
MCP reserves stdout for protocol messages. `serveStdio()` sends Uni's logging
to stderr, so you can call `info(...)` and `debug(...)` in your tools.
:::

## How methods become tools

- Each public method of the registered trait is a tool with the method's name.
  Tool names must match `[a-zA-Z0-9_-]{1,128}` and be unique across all
  registered services. Otherwise `withTools` fails.
- The method signature defines the tool's input schema:

  | Scala type | JSON Schema |
  |------------|-------------|
  | `Int`, `Long`, `Short`, `Byte`, `BigInt` | `integer` |
  | `Float`, `Double` | `number` |
  | `Boolean` | `boolean` |
  | `String`, `Char`, `Instant`, `UUID`, `ULID` | `string` |
  | enums | `string`, or `oneOf` with one tagged `object` per case when a case has parameters |
  | `Seq[A]`, `Set[A]`, `Array[A]` | `array` with `items` |
  | `Map[String, A]` | `object` with `additionalProperties` |
  | case classes | nested `object` schemas |

- Parameters with a default value or an `Option` type are optional. The rest
  are in `required`.
- For an async tool, return `Rx[A]`. The server waits for it and serializes `A`.
- The client gets results as text content. A `String` is plain text, and any
  other type is JSON.
- An exception from a tool becomes an `isError: true` result. Malformed
  arguments return a JSON-RPC `-32602` error.

To register several services on one server, call `withTools[...]` once for each.

## 4. Package it

**JVM.** During development, point the client at sbt:

```json
{ "command": "sbt", "args": ["--error", "run"] }
```

**Scala Native.** Enable `sbt-scala-native` with `enablePlugins(ScalaNativePlugin)`,
and build one binary:

```
sbt> nativeLink
```

sbt prints the path of the linked binary. The binary is self-contained, so you
can copy it anywhere and use it as the `command`.

**Scala.js.** Enable `sbt-scalajs`, set `scalaJSUseMainModuleInitializer := true`,
and link the script:

```
sbt> fullLinkJS
```

Run the script that sbt prints with `node`.

## 5. Register with an MCP client

Any MCP client can launch the server. Each client has its own registration steps.

**Claude Code.** Register the command with `claude mcp add`:

```
claude mcp add weather -- /path/to/weather-server
```

To share the server with everyone working on a repository, use the project
scope (`claude mcp add --scope project ...`), which records it in a `.mcp.json`
file at the project root:

```json
{
  "mcpServers": {
    "weather": {
      "type": "stdio",
      "command": "/path/to/weather-server"
    }
  }
}
```

**Claude Desktop.** Add the same `mcpServers` entry to
`claude_desktop_config.json`. To open the file, select **Settings**, then
**Developer**, then **Edit Config**.

Other clients, such as VS Code and Cursor, have similar settings. See their
documentation for the file location and schema.

## 6. Try it out

The MCP Inspector lists your tools and lets you call them:

```
npx @modelcontextprotocol/inspector /path/to/weather-server
```

You can also type a session by hand, since each message is one JSON line:

```
$ ./weather-server
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}
{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"weather","version":"0.1.0"}}}
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"forecast","arguments":{"city":"Tokyo"}}}
{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"{\"city\":\"Tokyo\",\"temperature\":22.5,\"condition\":\"sunny\"}"}],"isError":false}}
```

## HTTP transport

The same server also speaks the MCP Streamable HTTP transport. `httpHandler`
returns a Uni [`RxHttpHandler`](/http/server) that answers each POSTed JSON-RPC
message. Mount it on the HTTP server of any platform:

```scala
import wvlet.uni.http.Http

val mcp = MCP.server
  .withName("weather")
  .withTools[WeatherService](WeatherServiceImpl())

// JVM (built-in server, or Netty with uni-netty)
Http.server.withPort(8080).withRxHandler(mcp.httpHandler).start()
// Scala.js (Node.js)
Http.server.withPort(8080).withRxHandler(mcp.httpHandler).start()
// Scala Native
Http.server.withPort(8080).withRxHandler(mcp.httpHandler).start()
```

On the JVM, `Http.server` uses Uni's built-in server. To use Netty, add `uni-netty`:

```scala sbt
libraryDependencies += "org.wvlet.uni" %% "uni-netty" % "__UNI_VERSION__"
```

Register an HTTP server by its URL. In Claude Code:

```
claude mcp add --transport http weather http://localhost:8080/mcp
```

In a project-scope `.mcp.json`:

```json
{
  "mcpServers": {
    "weather": {
      "type": "http",
      "url": "http://localhost:8080/mcp"
    }
  }
}
```

::: warning Origin checking
The MCP spec requires protection against DNS rebinding. By default, the server
accepts a request with an `Origin` header only from localhost. To serve browser
clients from another origin, register it:

```scala
MCP.server.withAllowedOrigins("https://app.example.com")
```
:::

## Call an MCP server from Scala

`MCP.client` speaks the Streamable HTTP transport. Use it to discover and call
the tools of any MCP server from the JVM, Scala Native, or Scala.js on Node.js.

```scala
import wvlet.uni.ai.mcp.MCP
import wvlet.uni.rx.RxResource
import wvlet.uni.json.JSON.{JSONObject, JSONString}

@main def run(): Unit =
  val session = RxResource
    .fromAutoCloseable(
      // performs initialize + notifications/initialized
      MCP.client.withName("weather-agent").connect("http://localhost:8080/mcp")
    )
    .use { client =>
      for
        tools  <- client.listTools()
        result <- client.callTool("forecast", JSONObject(Seq("city" -> JSONString("Tokyo"))))
      yield
        println(tools.map(_.name)) // Vector(forecast)
        println(result.isError) // false — tool failures are results, not exceptions
        println(result.content) // Vector(Text(...))
    }
  session.run()
```

`connect` runs the `initialize` handshake and returns an `Rx[MCPClient]`. The
client calls `tools/list`, `tools/call`, and `ping`. `listTools()` returns each
tool's name, description, and input schema as `MCPToolInfo`, so you need no
generated client code.

`RxResource.fromAutoCloseable(...).use { ... }` calls `close()` after the body
completes or fails. Each call sends a blocking HTTP POST when its `Rx` runs, so
`session.run()` runs the whole session on the current thread.

`MCP.client` returns an `MCPClientConfig`. Set its options with `withXXX(...)`:

| Method | Default | Purpose |
|--------|---------|---------|
| `withName(name)` | `uni-mcp-client` | Client name sent in `initialize` |
| `withVersion(version)` | `0.1.0` | Client version sent in `initialize` |
| `withProtocolVersion(v)` | `2025-06-18` | MCP protocol version to request |
| `withHttpClientConfig(config)` | `Http.client` | Timeouts, filters, and channel of the HTTP transport |

The client never retries, because a retried `tools/call` could run a tool twice.

JSON-RPC errors and HTTP failures throw `MCPClientException(code, message)`. The
`code` is one of these:

- The JSON-RPC error code, such as `-32602`.
- The HTTP status of an error response, such as `401`.
- `MCPClientException.NoResponse` (`0`) when the client gets no usable response, such
  as when the connection is refused.

A failing tool returns `MCPToolResult(isError = true)` and does not throw.

## Scope

Uni supports the MCP tools capability over stdio and Streamable HTTP, with
protocol versions `2025-06-18` and `2025-03-26`. Resources and prompts are not
supported. Tool dispatch uses Uni [RPC](/http/rpc), so parameter matching, default
values, and error statuses work as in Uni RPC.

To trace MCP calls, see [Telemetry](/http/telemetry#mcp-spans).
