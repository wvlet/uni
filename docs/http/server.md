# REST server

`Http.server` runs an HTTP server on the JVM, Scala.js (Node.js), and
Scala Native, all from the `uni` module. Handlers, filters, the annotation
router, [RPC](./rpc), [Server-Sent Events](./sse), and [WebSocket routes](#websocket)
are the same on every platform. Only backend tuning options differ. On the JVM,
the optional `uni-netty` module runs the same code on [Netty](https://netty.io/).

## Quick start

```scala sbt
libraryDependencies += "org.wvlet.uni" %% "uni" % "__UNI_VERSION__"
```

```scala
import wvlet.uni.http.{HttpMethod, Request, Response}
import wvlet.uni.http.router.{Endpoint, Router}
import wvlet.uni.http.Http
import wvlet.uni.http.router.RouterHandler

// Define a controller
class UserController:
  @Endpoint(HttpMethod.GET, "/users")
  def listUsers(): String = """["alice", "bob"]"""

  @Endpoint(HttpMethod.GET, "/users/:id")
  def getUser(id: String): String = s"""{"id": "${id}"}"""

// Create router and start server
val router = Router.of[UserController]
val handler = RouterHandler(router)

Http
  .server
  .withPort(8080)
  .withRxHandler(handler)
  .start { server =>
    println(s"Server running on port ${server.localPort}")
    // The server stops when this block returns
    server.awaitTermination()
  }
```

On Node.js, call `.start()` without the block. `awaitTermination()` returns at once there, so the
block form would stop the server immediately.

## Cross-platform servers

`Http.server` picks the platform's backend:

| Platform | Backend for `Http.server` | Backend-only options |
|----------|---------------------------|----------------------------------|
| **JVM** | Netty when `uni-netty` is on the classpath, otherwise the built-in server | `Netty.options` (`wvlet.uni.http.netty.Netty`) |
| **Scala.js** | Node.js `http` | — (all settings are shared) |
| **Scala Native** | native sockets | `Native.options` (`wvlet.uni.http.Native`) |

`Http.server` takes these builder methods on every platform:

```scala skip
.withPort(8080)                       // 0 picks a random free port
.withHost("0.0.0.0")                  // default 127.0.0.1 (loopback only)
.withName("my-server")
.withHandler(f: Request => Response)        // sync handler
.withRxHandler(f: Request => Rx[Response])  // async handler
.withRPCHandler(router: RPCRouter)          // RPC methods of a service trait
.withFilter(filter)                         // RxHttpFilter
.start { server => ... }                    // stops when the block returns. Don't use on Node.js
.startAndAwait { server => rx }             // stops when the Rx completes, on every platform
.start()                                    // returns the HttpServer
```

Add `uni-netty` to use Netty's own options, such as native transport and
handler executor threads. Handlers, routers, and filters stay the same:

```scala sbt
// Optional: serve Http.server on Netty (JVM only; pulls in uni transitively)
libraryDependencies += "org.wvlet.uni" %% "uni-netty" % "__UNI_VERSION__"
```

[`examples/rpc-native`](https://github.com/wvlet/uni/tree/main/examples/rpc-native)
serves a typed RPC API with one `Main` for the JVM and Scala Native.

### Tuning one backend

`Http.server` takes the limits and timeouts the backends share. Unset settings
keep the backend's default, and each backend applies the ones it supports:

| Setting | Default | Ignored by |
|---------|---------|------------|
| `withMaxContentLength(bytes)` | 1 MiB (Netty: 64 KiB) | — |
| `withMaxInitialLineLength(bytes)` | 4 KiB | Node.js (its `maxHeaderSize` covers the request line) |
| `withMaxHeaderSize(bytes)` | 8 KiB (Node.js: 16 KiB) | — |
| `withRequestReadTimeoutMillis(ms)` / `noRequestReadTimeout` | 30 s (Node.js: 300 s) | — |
| `withIdleTimeoutMillis(ms)` | 30 s (Node.js: 5 s; Netty: the request read timeout covers it) | — |
| `withWriteTimeoutMillis(ms)` / `noWriteTimeout` | 30 s (Netty: off) | Node.js |
| `withRequestDecompression` / `noRequestDecompression` | on | Node.js (never decodes) |
| `withMaxDecompressedRequestSize(bytes)` | 64 MiB | Node.js |
| `withMaxStreamingConnections(n)` | 256 (Native: worker threads minus up to 4) | Node.js |
| `withShutdownTimeoutMillis(ms)` | 30 s | Node.js |
| `withWebSocketMaxFrameSize(bytes)`, `withWebSocketPingIntervalMillis(ms)` | 1 MiB, off | — |

For an option only one backend has, pass that backend's options to
`withBackend`: `Netty.options` on the JVM, or `Native.options` on Scala Native.
Each backend applies only its own options, so options for several platforms can
be passed together. Keep the server code shared and bind the options per
platform with `Design`:

```scala
// shared
import wvlet.uni.design.Design
import wvlet.uni.http.{Http, HttpServer, Response, ServerOptions}

val serverDesign = Design
  .newDesign
  .bindProvider[ServerOptions, HttpServer] { options =>
    Http.server.withPort(8080).withHandler(_ => Response.ok("ok")).withBackend(options).start()
  }
  .onShutdown(_.stop())
```

```scala
// .jvm/src/main/scala
import wvlet.uni.http.netty.Netty
val platformDesign = Design
  .newDesign
  .bindInstance[ServerOptions](Netty.options.withHandlerExecutorThreads(8).withShutdownHook)
```

```scala skip
// .native/src/main/scala
import wvlet.uni.design.Design
import wvlet.uni.http.Native
val platformDesign = Design
  .newDesign
  .bindInstance[ServerOptions](Native.options.withWorkerThreads(32))
```

On Scala Native, `workerThreads` bounds how many requests run at once. The
default is one worker per core, between 4 and 16. Raise it for handlers that
block or for many slow clients. On a host with fewer than 4 cores and
non-blocking handlers, `withWorkerThreads(cores)` gives the lowest latency.

### JVM-only apps: `Netty.server`

When a project only runs on the JVM, `Netty.server` (`wvlet.uni.http.netty.Netty`)
builds the Netty server directly, with every setting on one config. A missing
`uni-netty` dependency then fails at compile time, not at `start()`:

```scala
import wvlet.uni.http.Response
import wvlet.uni.http.netty.Netty

Netty
  .server
  .withPort(8080)
  .withHandlerExecutorThreads(8)
  .withGracefulShutdown(quietPeriodSeconds = 2, timeoutSeconds = 15)
  .withHandler(_ => Response.ok("ok"))
  .start { server =>
    println(s"Listening on ${server.localAddress}")
    server.awaitTermination()
  }
```

::: tip Garbage collector on Scala Native
Use Scala Native 0.5.13 or later with its default collector, Immix. On 0.5.12,
build with `nativeConfig ~= (_.withGC(scala.scalanative.build.GC.boehm))` instead.
Cap the heap at build time with `.withGarbageCollectorConfig(_.withMaxHeapSize(...))`,
or at run time with `GC_MAXIMUM_HEAP_SIZE`.
:::

## Defining endpoints

Mark controller methods with `@Endpoint` (`wvlet.uni.http.router.Endpoint`).
See [Router](./router) for combining controllers, controller providers, and
route matching.

```scala
import wvlet.uni.http.HttpMethod
import wvlet.uni.http.router.Endpoint

class ApiController:
  @Endpoint(HttpMethod.GET, "/health")
  def health(): String = "ok"

  @Endpoint(HttpMethod.POST, "/data")
  def createData(request: Request): Response =
    val body = request.content.toContentString
    Response.ok(s"Received: ${body}")

  @Endpoint(HttpMethod.DELETE, "/items/:id")
  def deleteItem(id: String): Response =
    Response.noContent
```

- `:name` in the path binds the method parameter of the same name.
- Other parameters of type `String`, a number type, `Boolean`, or `Option[T]` come from the query string. For example, `def search(query: String, limit: Int = 10)` serves `GET /search?query=hello&limit=20`.
- A `Request` parameter gives the method the headers and the raw body.

### Request body

Parameters not bound from the path or query string are read from the request body, decoded with a [Weaver](../core/weaver.md):

```scala
case class Message(role: String, text: String)
case class MessagesRequest(model: String, messages: Seq[Message])

class ChatController:
  // The whole JSON body decodes into `request`; `httpRequest` is the raw Request
  @Endpoint(HttpMethod.POST, "/v1/messages")
  def messages(request: MessagesRequest, httpRequest: Request): Reply = ???

  // Several body parameters: each is read from the JSON object field of its name
  @Endpoint(HttpMethod.POST, "/projects/:id/rename")
  def rename(id: String, name: String, tags: Seq[String]): Project = ???
```

- A single non-primitive parameter takes the whole body. A collection or map does so only when it is the only body parameter. Otherwise the body must be a JSON object, and each parameter reads the field of its name.
- Content types: JSON (`application/json`, `*+json`, or no `Content-Type`) and MessagePack (`application/msgpack`, `application/x-msgpack`).
- For a custom codec, put a `given Weaver[A]` in `A`'s companion object, or import it where you call `Router.of`.
- `RouterHandler(router).withWeaverConfig(config)` sets the [`WeaverConfig`](../core/weaver#configuration) for request bodies and returned values, for example to name the discriminator field of sealed traits. Give an OpenAPI document the same name with `OpenAPIConfig.withDiscriminatorFieldName`.
- A malformed or mismatched body returns 400, and the response never echoes the body. A required body in another content type returns 415.

### Streaming response bodies

`Response.byteStream` sends a body while an `Rx` produces it, so the body can be larger than memory:

```scala
import wvlet.uni.http.ContentType
import wvlet.uni.rx.Rx

val response = Response.byteStream(
  Rx.fromResource(openExport())(_.chunks), // Iterator[Array[Byte]]
  ContentType.TextCsv
)
```

- `Rx.fromResource` and `Rx.fromIterator` read the next chunk only when the client keeps up, and stop
  when it disconnects. The [limits of streaming RPC](./rpc#large-results) apply here too.
- If the `Rx` fails, the server closes the connection without ending the body, so the client sees a
  failure and not a short body.
- The body is not compressed, and it takes a `withMaxStreamingConnections` slot while it is sent.
- An HTTP/1.0 client gets the body (and Server-Sent Events) without chunked encoding, and the closed
  connection marks its end. Such a client can't tell a failed body from a complete one.
- A filter that wraps the streamed body handles `response.chunks` when `response.isByteStream`, and
  `response.events` when `response.isEventStream`. Streaming RPC uses either, depending on the client.

For text events, use [Server-Sent Events](./sse).

### Streaming request bodies

A request body is read into memory before the handler runs, up to
`withMaxContentLength`. For large uploads, mark the requests whose body the
handler reads as a stream instead:

```scala
import wvlet.uni.http.{Http, HttpContent, HttpMethod, Request, Response}

import java.nio.file.{Files, Paths, StandardCopyOption}

Http
  .server
  .withPort(8080)
  .withStreamingRequests(req => req.method == HttpMethod.PUT && req.path.startsWith("/files/"))
  .withHandler { (req: Request) =>
    req.content match
      case body: HttpContent.StreamContent =>
        val target = Paths.get("/data", req.path.stripPrefix("/files/"))
        Files.copy(body.openStream, target, StandardCopyOption.REPLACE_EXISTING)
        Response.ok
      case _ =>
        Response.notFound
  }
  .start()
```

The built-in JVM server and Scala Native read from the socket as the handler reads:

- The predicate sees the request head before the server reads any body bytes.
- Filters run before the server reads the body, so a filter that rejects the request stops it before the upload starts.
- A broken-off body answers 400 (malformed chunks), 408 (`withStreamingRequestTimeoutMillis`, default 1 hour), or 413 (`withMaxStreamingRequestSize`, default 1 GiB).
- Streamed bodies are not decompressed, and each upload takes a `withMaxStreamingConnections` slot while its handler runs.

Netty and Node.js buffer the body within `withMaxContentLength` first. The same handler works there, but the streaming limits don't apply.

## Request and response

```scala
request.method              // HttpMethod (GET, POST, etc.)
request.uri                 // Full URI string
request.path                // Path portion of URI
request.headers             // HttpHeaders
request.content             // HttpContent (request body)
request.getQueryParam("q")  // Option[String]
```

```scala
Response.ok                        // 200 OK
Response.ok("body")                // 200 with text body
Response.created                   // 201 Created
Response.noContent                 // 204 No Content
Response.badRequest("message")     // 400 Bad Request
Response.notFound                  // 404 Not Found
Response.notFound("message")       // 404 with message
Response.internalServerError(msg)  // 500 Internal Server Error

Response.ok
  .withTextContent("Hello")           // text/plain
  .withJsonContent("""{"a": 1}""")    // application/json
  .withBytesContent(bytes)            // application/octet-stream
  .withContent(HttpContent.json(str)) // Custom content
  .addHeader("X-Custom", "value")     // Add header
```

Controller methods may return:

| Return Type | Conversion |
|-------------|------------|
| `Response` | Returned as-is |
| `Rx[T]` | Async response. `T` is converted as in this table |
| `String` | 200 OK with text/plain |
| `Array[Byte]` | 200 OK with application/octet-stream |
| `Seq[T]` | 200 OK with JSON array |
| `Map[K, V]` | 200 OK with JSON object |
| `Option[T]` | Value or 204 No Content |
| `Unit` | 204 No Content |
| Other types | Serialized to JSON |

## Filters

Use `RxHttpFilter` to intercept requests and responses. Filters run in the order
that you add them:

```scala
import wvlet.uni.http.{RxHttpFilter, RxHttpHandler}

val loggingFilter = RxHttpFilter { (request, next) =>
  println(s"Request: ${request.method} ${request.path}")
  next
    .handle(request)
    .map { response =>
      println(s"Response: ${response.status}")
      response
    }
}

Http
  .server
  .withPort(8080)
  .withFilter(loggingFilter)
  .withFilter(authFilter)
  .withRxHandler(handler)
  .start()
```

To protect a server with identity-provider tokens, see [Authentication](./auth).
For filters on specific controllers, see [Router with Filters](./router#router-with-filters).

### Handling errors in a filter

An exception from a controller reaches the enclosing filters as a failed `Rx`, so a filter can map it to a response:

```scala
val errorFilter = RxHttpFilter { (request, next) =>
  next
    .handle(request)
    .recover {
      case e: IllegalArgumentException => Response.badRequest(e.getMessage)
    }
}
```

An exception that no filter recovers from becomes a generic 500. A `ServiceException` is different. If you throw `ServiceStatus.NOT_FOUND_U5.newException("no such user")`, the server answers with the status 404, the `X-RPC-Status` header, and the [RPC error body](./rpc#serviceexception). A failed `Rx` skips `map`, so put a filter that decorates every response outside the error filter.

### Passing data from a filter to controllers

A filter can attach server-side attributes to the request, for example the identity that an authentication filter resolved. Attributes never come from the client, so a client cannot spoof them with headers:

```scala
import wvlet.uni.http.{Request, RequestAttribute, RequestAttributes, RxHttpFilter}

object Auth:
  // Keys compare by identity: share this instance rather than re-creating it by name
  val Identity: RequestAttribute[User] = RequestAttribute("identity")

  val filter = RxHttpFilter { (request, next) =>
    authenticate(request) match
      case Some(user) => next.handle(request.withAttribute(Identity, user))
      case None       => Rx.single(Response.unauthorized)
  }

class ProfileController:
  @Endpoint(HttpMethod.GET, "/me")
  def me(request: Request): User = request.attribute(Auth.Identity).get

  // Or take the attributes alone
  @Endpoint(HttpMethod.GET, "/me/name")
  def name(attributes: RequestAttributes): String = attributes.get(Auth.Identity).get.name
```

### Access log

`HttpAccessLogFilter` writes one entry per request. The fields, such as `method`, `path`, `status_code`, and `response_time_ms`, have the same names as in Airframe's `HttpLogger`:

```scala
import wvlet.uni.http.{HttpAccessLogConfig, HttpAccessLogFilter, HttpAccessLogWriter}
import wvlet.uni.log.FileLogHandlerConfig

val accessLog = HttpAccessLogFilter(
  HttpAccessLogWriter.jsonFile(FileLogHandlerConfig("log/http_server.json")),
  HttpAccessLogConfig()
    .withStreamWriter(HttpAccessLogWriter.jsonFile(FileLogHandlerConfig("log/http_stream.json")))
)

Http
  .server
  .withFilter(accessLog.andThen(authFilter)) // outermost, so it sees the final response
  .withRxHandler(RouterHandler(router))
  .start()

// In an inner filter or a controller
HttpAccessLogFilter.addEntry(request, "user_id", user.id)
```

- The log shows credential headers such as `authorization`, `cookie`, `x-api-key`, `x-goog-api-key`, and `x-amz-security-token` as `[redacted]`. Use `withRedactedHeaders(...)` and `withExcludedHeaders(...)` to change the lists.
- `@Endpoint` and RPC calls also log `rpc_method` and `rpc_args`. The log leaves out parameters marked `@secret` (`wvlet.uni.surface.secret`), and `noRpcArgs()` turns `rpc_args` off.
- When a streamed response (SSE, `Response.byteStream`, or streaming RPC) ends, the filter writes a second entry to the stream writer. Its `stream_event_count` counts the chunks sent, which for streaming RPC in binary frames include the end frame.
- For Fluentd or another sink, implement `HttpAccessLogWriter.write(entry: Map[String, Any])`.

### CORS

`CorsFilter` lets a page on another origin call the server. The filter answers preflights and adds `Access-Control-Allow-Origin` for allowed origins. The default `CorsPolicy` allows no origin:

```scala
import wvlet.uni.http.{CorsFilter, CorsPolicy, HttpMethod}

val cors = CorsFilter(
  CorsPolicy()
    .withAllowedOrigins("https://app.example.com", "http://localhost:5173")
    .withAllowedMethods(HttpMethod.GET, HttpMethod.POST)
    .withAllowCredentials(true)
)

Http
  .server
  .withFilter(accessLog) // outermost
  .withFilter(cors)      // a server filter, so it also answers preflights for unrouted paths
  .withRxHandler(RouterHandler(router))
  .start()
```

- `withAllowedOrigins` matches exactly. For patterns, use `withOriginFilter(o => pattern.matches(o))` and anchor the pattern at the end. You cannot combine `"*"` with `withAllowCredentials(true)`.
- By default a preflight may ask for any request header. `withAllowedHeaders(...)` limits them, and `withExposedHeaders(...)` lets the page read more response headers, such as `X-RPC-Status`.
- `CorsFilter` turns a failure on an allowed origin into its error response: the status of a `ServiceException`, or else a 500 whose body follows the server's [`withDetailedErrors`](#security-defaults). Add an error filter that maps exceptions to statuses after `CorsFilter`, so that it runs inside it.
- CORS controls what a page can read. It does not authenticate requests. WebSocket upgrades use [`withAllowedOrigins`](#allowed-origins) on the server instead.

## Server configuration

### Request decompression

The Netty, built-in JVM, and Scala Native servers decode request bodies sent with `Content-Encoding: gzip` or `deflate` before any filter sees them. Other encodings such as `br` pass through unchanged.

- A body that decodes to more than `withMaxDecompressedRequestSize` (default 64 MiB) gets 413. The decoded body must also fit in `withMaxContentLength`.
- `.noRequestDecompression` passes the compressed bytes to the handler, for example to authenticate a request before inflating it.
- On Scala Native, the server links zlib (`libz`).

### Security defaults

| Default | Opt out |
|---------|---------|
| Bind to `127.0.0.1`, so a dev or sidecar server is not reachable from the network | `.withHost("0.0.0.0")` for Docker, Kubernetes, or any server other hosts must reach |
| 500 responses say only `Internal Server Error`; the full exception is logged on the server | `.withDetailedErrors(true)` for development, and `RPCHandler(router).withDetailedErrors(true)` for RPC |
| On a loopback server, a `Host` other than `localhost`, `*.localhost`, `127.0.0.1`, or `[::1]` gets 403 (DNS rebinding) | `.withAllowedHosts("app.example.com", "*.internal.example")`, or `.noHostCheck` |
| WebSocket upgrades from another browser origin get 403 | `.withAllowedOrigins("https://app.example.com")`, or `"*"` |
| Bounded request size and request read time, and on the built-in JVM server and Scala Native, response write time | The settings in [Tuning one backend](#tuning-one-backend) |
| Strict request parsing, and CR, LF, or NUL in a header is rejected | — |

TLS is not built in: terminate HTTPS at a reverse proxy or load balancer.

A public API server usually reviews these together:

- `.withMaxContentLength(n)`: the largest request body the API accepts.
- `.withIdleTimeoutMillis(ms)`: longer than the idle timeout of the load balancer in front, or the server closes connections the balancer still reuses.
- `.withMaxStreamingConnections(n)`: the number of concurrent streamed responses. Streams over the limit get 503.
- `.withHost("0.0.0.0")` / `.withAllowedHosts(...)`: required behind a load balancer or in a container.

### Server lifecycle

```scala
// Start and get server instance
val server = Http
  .server
  .withPort(8080)
  .withRxHandler(handler)
  .start()

println(s"Running on port ${server.localPort}")
server.isRunning  // true

// Stop when done
server.stop()
server.isRunning  // false
```

`stop()` waits up to `withShutdownTimeoutMillis` (30 s) for in-flight requests.
The block form `start { server => ... }` stops the server when the block returns.
On Node.js, that is before the server starts to listen, since it listens only after `start()` returns. Use `startAndAwait { server => rx }`
or `server.whenReady` there before you read `localPort` or `isRunning`.

## Static files

`StaticFiles` serves files from a directory, such as a built web frontend, next to your API on the
same server. It is a filter: a `GET` for a file under the root returns the file, and every other
request goes on to your handler.

```scala
import wvlet.uni.http.{Http, StaticFiles}

Http
  .server
  .withPort(8080)
  .withFilter(StaticFiles("dist").withSpaFallback(true))
  .withRxHandler(api)
  .start()
```

| Request | Response |
|---------|----------|
| `GET /assets/app.js` | The file, as `text/javascript; charset=utf-8` |
| `GET /` or `GET /docs/` | The directory's `index.html` (`withIndexFile` changes the name) |
| `POST /assets/app.js`, `GET /api/users` | Your handler |
| `GET /chats/42` from a browser, unknown to your handler | `index.html`, with `withSpaFallback(true)` |

It works on the JVM, Node.js, and Scala Native. Add `StaticFiles` after an
authentication filter to protect the files, or before it to keep them public.

- A path that could leave the root, a symbolic link, a Windows directory junction, or a dotfile is never served. The request goes on to your handler, as for a missing file. `.well-known/` is served, and `withDotfiles(true)` serves other dotfiles. There are no directory listings.
- Unknown extensions are served as `application/octet-stream` with `nosniff`. Add a type with `withContentType("glb", ContentType("model/gltf-binary"))`.
- Files get an `ETag` and `Cache-Control: no-cache`. Change the policy with `withCacheControl("max-age=3600")` or `noCacheControl`.
- Range requests get `206 Partial Content`, so a `<video>` can seek and a download can resume. Several ranges come as `multipart/byteranges` when there are at most 16, they don't overlap, and they have at most 1 MiB in total; otherwise the response is the whole file.

A handler can stream a file, or part of one, too: `Response.ok(HttpContent.FileContent(path,
offset, length, Some(contentType)))`.

## WebSocket

Every server backend supports WebSocket. Routes are registered by path, next to the
REST router on the same port. The server creates a new `WebSocketHandler` for each connection, so a
handler may hold per-connection state. Every callback has a no-op default. For the client and the
full callback list, see [WebSocket client](./websocket).

```scala
import wvlet.uni.http.{WebSocketContext, WebSocketHandler}
import wvlet.uni.http.Http

Http
  .server
  .withPort(8080)
  .withWebSocketRoute("/ws/echo") { request =>
    new WebSocketHandler:
      override def onOpen(ctx: WebSocketContext): Unit =
        ctx.send("welcome")
      override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
        ctx.send(s"echo: ${message}")
      override def onBinaryMessage(ctx: WebSocketContext, message: Array[Byte]): Unit =
        ctx.send(message)
      override def onClose(ctx: WebSocketContext): Unit =
        println("connection closed")
      override def onError(ctx: WebSocketContext, e: Throwable): Unit =
        println(s"error: ${e.getMessage}")
  }
  .start()
```

`ctx.send(...)` and `ctx.close(code, reason)` are safe to call from any thread.
Inbound messages are limited by `withWebSocketMaxFrameSize` (1 MiB by default).

### Allowed origins

The server accepts same-origin pages and clients that send no `Origin`. Any other
origin gets 403. Allow a front end on another origin, such as a Vite dev
server, explicitly:

```scala
Http
  .server
  .withPort(8080)
  .withAllowedOrigins("http://localhost:5173", "https://app.example.com")
  .withWebSocketRoute("/ws") { _ => chatHandler }
```

### Gating the upgrade with a filter

Pass an `RxHttpFilter` to authenticate the upgrade. A 2xx response allows the
upgrade. A non-2xx response or an empty `Rx` rejects it. Attributes that the
filter adds are visible through `ctx.request`:

```scala
import wvlet.uni.http.{Response, RxHttpFilter, WebSocketContext, WebSocketHandler}
import wvlet.uni.http.Http
import wvlet.uni.rx.Rx

val authFilter = RxHttpFilter { (request, next) =>
  request.header("Authorization") match
    case Some(token) if isValid(token) =>
      next.handle(request.addHeader("X-User", userOf(token)))
    case _ =>
      Rx.single(Response.unauthorized)
}

Http
  .server
  .withPort(8080)
  .withWebSocketRoute("/ws/secure", authFilter) { request =>
    new WebSocketHandler:
      override def onOpen(ctx: WebSocketContext): Unit =
        ctx.send(s"hello ${ctx.request.header("X-User").getOrElse("anonymous")}")
  }
  .start()
```

### Readable rejections

Node.js and browser clients can't read the HTTP status of a rejected upgrade.
Register the route with `withCloseOnRejection()` to make the status readable. A
filter rejection then accepts the upgrade and closes at once. The close code is
4000 plus the HTTP status, such as 4401 or 4403, and the reason is the response body:

```scala
import wvlet.uni.http.WebSocketRoute

Http
  .server
  .withPort(8080)
  .withWebSocketRoute(
    WebSocketRoute("/ws/secure", _ => chatHandler, authFilter).withCloseOnRejection()
  )
  .start()
```

Origin and host checks still answer plain HTTP 403.

### Relaying to an upstream

`WebSocketRelay` pipes a session to an upstream WebSocket server, for example from a voice client
to a model's realtime API, and reports each session's usage for metering:

```scala
import wvlet.uni.http.{Request, WebSocketRelay, WebSocketRoute}

Http
  .server
  .withPort(8080)
  .withWebSocketRoute(
    WebSocketRoute(
      "/v1/realtime",
      request =>
        WebSocketRelay(
          Request.get("wss://api.example.com/v1/realtime").withBearerToken(apiKey)
        ).withStatsReporter { stats =>
          meter(request, stats.durationMillis, stats.bytesToUpstream)
        }.newHandler(),
      authFilter
    ).withCloseOnRejection()
  )
  .start()
```

See [Relaying a session](./websocket#relaying-a-session) for the queueing and close-code rules.
