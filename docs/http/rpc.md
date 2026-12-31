# RPC

Uni RPC serves the methods of a Scala trait over HTTP and calls them from a typed client. The router builds the routes from the trait, Weaver encodes the arguments, and `ServiceStatus` codes report errors. RPC runs on the JVM, Scala.js, and Scala Native.

```scala
import wvlet.uni.http.rpc.*

case class User(id: Long, name: String, email: String)

// Define a service trait
trait UserService:
  def getUser(id: Long): User
  def createUser(name: String, email: String): User

class UserServiceImpl extends UserService:
  def getUser(id: Long): User                       = User(id, "Alice", "alice@example.com")
  def createUser(name: String, email: String): User = User(1L, name, email)

// Create a router from the implementation
val router = RPCRouter.of[UserService](UserServiceImpl())
// Generates: POST /<package>.UserService/getUser, POST /<package>.UserService/createUser
```

## Defining an RPC service

Define your service API as a Scala trait, then write an implementation:

```scala reset
case class User(id: Long, name: String, email: String)

trait UserService:
  def getUser(id: Long): User
  def createUser(name: String, email: String): User
  def listUsers(limit: Int = 10): Seq[User]

class UserServiceImpl extends UserService:
  def getUser(id: Long): User =
    User(id, "Alice", "alice@example.com")

  def createUser(name: String, email: String): User =
    User(1L, name, email)

  def listUsers(limit: Int): Seq[User] =
    Seq(User(1L, "Alice", "alice@example.com"))
```

Methods can return `Rx[T]` for asynchronous responses. The router unwraps the return type:

```scala
import wvlet.uni.rx.Rx

trait AsyncUserService:
  def getUser(id: Long): Rx[User]
```

## Creating an RPC router

`RPCRouter.of[T]` reads the methods of `T` at compile time and builds the routes:

```scala reset
val impl = UserServiceImpl()
val router = RPCRouter.of[UserService](impl)

// Inspect generated routes
router.routes.foreach { route =>
  println(s"${route.path}")
}
// /com.example.api.UserService/getUser
// /com.example.api.UserService/createUser
// /com.example.api.UserService/listUsers

// Look up a specific route
val route = router.findRoute("getUser")
```

All routes use `POST` with the path format `/{serviceName}/{methodName}`, where `serviceName` is the trait's fully qualified name.

The type argument `T` decides the route prefix and the endpoint set, so always pass the service
trait. Without it, `RPCRouter.of(impl)` uses the implementation class name in the routes, and a
client built with `RPCClient.of[UserService]` gets `404 Not Found` for every call.

Every public method of `T` becomes an endpoint, including methods from your own base traits.
Methods from library traits, such as `scala.*`, `java.*`, and `LogSupport`, are never exposed.
Annotate a method with `@rpcIgnore` to keep it out of the RPC endpoints:

```scala reset
trait UserService:
  def getUser(id: Long): User
  @rpcIgnore
  def cacheStats: String = "..." // callable in-process only
```

`RPCClient` uses the same rules, so the client and the server have the same endpoints.

### Request format

Parameters are sent as JSON in the request body:

```json
{
  "request": {
    "id": 42
  }
}
```

Parameter names match in any case style, so `userId`, `user_id`, and `user-id` match the same parameter. A missing `Option[T]` parameter is `None`, and a missing parameter with a default value uses the default.

### Server-provided parameters

A `RequestAttributes` parameter is not part of the request body. The server fills it from the request, e.g. with the identity that [`AuthFilter`](./auth#identity-in-rpc-methods) stored:

```scala
import wvlet.uni.http.RequestAttributes

trait ProjectApi:
  def listProjects(attrs: RequestAttributes, limit: Int): Seq[Project]
```

Clients send only `limit`, and a body field named `attrs` is ignored. RPC methods can't take a `Request` parameter; `RPCRouter.of` refuses one.

## Serving RPC

`withRPCHandler` serves a router with [`Http.server`](./server). It needs only the `uni` module on the JVM, Scala.js, and Scala Native:

```scala
import wvlet.uni.http.Http

Http
  .server
  .withPort(8080)
  .withRPCHandler(router)
  .start { server =>
    println(s"RPC server on ${server.localAddress}")
    server.awaitTermination()
  }
```

On Node.js, start it without the block, since `awaitTermination()` returns at once there:

```scala
Http.server.withPort(8080).withRPCHandler(router).start()
```

`withRPCHandler(router)` is a shortcut for `withRxHandler(RPCHandler(router))`. Use `RPCHandler` (`wvlet.uni.http.rpc`) directly to configure it or to combine it with other handlers. `RPCHandler` wraps `RPCDispatcher`, which also serves [Electron IPC](./electron).

### JSON format options

To change how arguments and results are written as JSON, give the router a [`WeaverConfig`](../core/weaver#configuration). For example, name the field that tells the cases of a sealed trait or an enum apart, or leave out `None` fields:

```scala reset
import wvlet.uni.weaver.WeaverConfig

val config = WeaverConfig()
  .withDiscriminatorFieldName("type")
  .withOmitNoneFields(true)

val router = RPCRouter.of[UserService](impl).withWeaverConfig(config)
```

- HTTP, Electron, and [MCP](../mcp/) tools of the router follow the config, including the MCP tool schemas.
- A Uni client needs the same config: `RPCClient.of[UserService].withWeaverConfig(config)`. Generated clients use the default config.

## Generating a client

Generate a typed client from the service trait with the `sbt-uni` plugin. The
generated client has the trait's abstract methods, so the compiler checks every call.

::: tip JVM build-time only
Client generation runs in sbt on the JVM. The generated client is ordinary code
that compiles for any platform that the trait supports.
:::

### Enable the plugin

In `project/plugins.sbt`:

```scala sbt
// project/plugins.sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
addSbtPlugin("org.wvlet.uni" % "sbt-uni" % "__UNI_VERSION__")
```

In `build.sbt`, enable `UniPlugin` on the project that should contain the
generated client, depend on the project that defines the service trait, and list
your generation targets:

```scala sbt
lazy val app = project
  .enablePlugins(UniPlugin)
  .dependsOn(api) // project containing UserService
  .settings(
    uniHttpClients := Seq("com.example.api.UserService:both:com.example.client")
  )
```

`compile` regenerates the clients, with the Uni version that the app depends on.

### Target spec format

Each entry is `"fullyQualifiedTrait:clientType[:targetPackage]"`:

| Part | Values | Notes |
|------|--------|-------|
| `clientType` | `sync`, `async`, `both`, `rpc` | `rpc` is an alias for `sync` |
| `targetPackage` | optional | defaults to the trait's package |

```scala sbt
uniHttpClients := Seq(
  "com.example.api.UserService:rpc",                       // SyncClient, default package
  "com.example.api.OrderService:both:com.example.client"   // Sync + Async clients
)
```

To change the output directory, set `uniHttpCodegenOutDir`. The default is
`Compile / sourceManaged`.

### Using the generated client

Generation writes an `object <ServiceName>Client` with a `SyncClient`, an
`AsyncClient`, or both. Each one wraps an [HTTP client](./client). Create one
with an HTTP client that points at the server's base URL:

```scala
import wvlet.uni.http.Http
import com.example.client.UserServiceClient

// Sync — methods return the declared types directly
val sync = UserServiceClient.SyncClient(
  Http.client.withBaseUri("http://localhost:8080").newSyncClient
)
val user: User = sync.getUser(42)

// Async — methods return Rx[...]
val async = UserServiceClient.AsyncClient(
  Http.client.withBaseUri("http://localhost:8080").newAsyncClient
)
async.getUser(42).map(user => println(user.name))
```

- A trait method that returns `Rx[A]` returns `A` from `SyncClient` and `Rx[A]` from `AsyncClient`.
- Primitive type arguments come out as `Any`, so `Rx[Int]` becomes `Rx[Any]`. Wrap such values in a case class to keep their type.
- `AsyncClient` returns `RxStream[A]` for a method that returns [`RxStream[A]`](#streaming-results). `SyncClient` leaves such methods out.

### Writing a client by hand

Without codegen, write the client with `RPCClient` directly. `RPCClient.of[T]`
holds the method codecs for `T`, and `newSyncClient(http)` or
`newAsyncClient(http)` binds them to an HTTP client. `call` takes the method name
followed by its arguments in declaration order, leaving out `RequestAttributes`
parameters. A wrong number of arguments fails the call:

```scala reset
import wvlet.uni.http.{Http, HttpSyncClient}
import wvlet.uni.http.rpc.RPCClient

class UserServiceClient(http: HttpSyncClient) extends UserService:
  private val rpc = RPCClient.of[UserService].newSyncClient(http)

  def getUser(id: Long): User                       = rpc.call("getUser", id)
  def createUser(name: String, email: String): User = rpc.call("createUser", name, email)
  def listUsers(limit: Int): Seq[User]              = rpc.call("listUsers", limit)

val client = UserServiceClient(Http.client.withBaseUri("http://localhost:8080").newSyncClient)
```

The async form returns `Rx[A]`:

```scala reset
val rpc = RPCClient
  .of[UserService]
  .newAsyncClient(Http.client.withBaseUri("http://localhost:8080").newAsyncClient)
rpc.call[User]("getUser", 42L).map(user => println(user.name))
```

An `RPCClient` has no connection state, so bound clients can share one instance.

## Streaming results

A method can deliver more than one value: a model's tokens, progress updates, or log lines.
Declare it with the return type `RxStream[A]` (`wvlet.uni.rx.RxStream`), an `Rx` that marks the
method as streaming. Call it with `stream` instead of `call`, and the client receives each value
as the server emits it:

```scala reset
import wvlet.uni.rx.{Rx, RxStream}

trait ChatApi:
  def streamReply(prompt: String): RxStream[String]

class ChatApiImpl extends ChatApi:
  // Wrap any Rx: a model's token stream, a queue, an interval
  def streamReply(prompt: String): RxStream[String] =
    RxStream(Rx.fromSeq(Seq("Hello", ", ", prompt)))

val rpc = RPCClient.of[ChatApi].newAsyncClient(Http.client.newAsyncClient)
rpc.stream[String]("streamReply", "Uni").run(token => print(token))
```

`RxStream(rx)` runs like `rx`. Rx operators such as `map` return a plain `Rx`, so wrap the
finished chain. A plain `call` to the same method gets the first value only.

- **Errors.** A failure before the method returns fails the `Rx` with an `HttpException`. A
  failure after the stream starts ends the stream and fails the `Rx` with the
  [`ServiceException`](#serviceexception).
- **Cut connections.** A stream that is cut fails the `Rx` with an `HttpException`, so it never looks
  like the end of the results.
- **No retry.** The client sends a streaming call once.
- **Cancellation.** Cancelling the `Rx`, by an unsubscribe or `take(n)`, stops the server stream.
- **Large results.** See [below](#large-results).
- **Platforms.** Servers and clients stream on the JVM, Scala.js, and Scala Native. For Electron,
  see [Electron](./electron#streaming-calls).

### Large results

A streaming method can return more data than fits in memory. Read it with `Rx.fromIterator` or
`Rx.fromResource`, which take the next element only once the server has room to send it:

```scala
trait LogApi:
  def readLog(name: String): RxStream[String]

class LogApiImpl(files: Map[String, String]) extends LogApi:
  def readLog(name: String): RxStream[String] =
    RxStream(Rx.fromResource(scala.io.Source.fromFile(files(name)))(_.getLines()))
```

When the client reads slowly, the method waits. When the client cancels or disconnects, the server
closes the file. This has a few limits:

- **Client.** The client slows the server down while its subscriber is busy. For asynchronous work
  on each value, use `parFlatMap(n)`, which reads on only when one of its `n` streams ends.
- **Live data.** For values that arrive over time, feed an `RxBoundedQueue` with `offer`, which
  waits while the queue is full. `Rx.queue`, `RxVar`, and timers can't be held back: Netty and
  Node.js keep their unsent values in memory, and on the built-in JVM server and the Native server,
  the thread that sends the value waits for the client.
- **Paused clients.** The built-in JVM server and the Native server close a connection whose client
  reads nothing for 30 seconds. Netty and Node.js keep it open, along with the file, until the
  client disconnects. Set the limit with [`withWriteTimeoutMillis`](./server), which Node.js doesn't
  support.

### Binary values

Streamed values travel as MessagePack, so `Array[Byte]`, alone or in a case class, is sent as raw
bytes:

```scala
case class LogBatch(offset: Long, records: Array[Byte])

trait ReplicationApi:
  def follow(offset: Long): RxStream[LogBatch]
```

A client accepts values of up to 16 MiB, and fails the stream for a larger one. Change the limit with
`Http.client.withMaxStreamValueBytes(bytes)`. The stream as a whole has no limit.

### Wire format

The client sends `Accept: text/event-stream, application/x-uni-rpc-stream`. The server answers a
client that lists both types with binary frames, and one that lists only `text/event-stream` with
[Server-Sent Events](./sse), one `data:` event with JSON per value. Clients and servers from before
binary frames therefore keep working with newer ones, over Server-Sent Events. That format has two
limits: a value may take at most 1 Mi characters of JSON, about 280 KB of `Array[Byte]`, and only the
HTTP client can notice a cut connection.

A frame is a 1-byte kind, the payload length as a 4-byte big-endian integer, and the payload:

| Kind | Payload |
|------|---------|
| 1: value | One value in MessagePack |
| 2: error | The JSON of the RPC error; the last frame |
| 3: end | Empty; the last frame |

To read a stream with `curl`, ask for events:

```bash
curl -N -H "Accept: text/event-stream" -H "Content-Type: application/json" \
  -d '{"request": {"prompt": "Uni"}}' http://localhost:8080/example.ChatApi/streamReply
```

A proxy may pass Server-Sent Events through at once but hold back a response of another type. If you
can't change the proxy, keep the client on Server-Sent Events:

```scala
import wvlet.uni.http.rpc.RPCDispatcher

val http = Http.client
  .addRequestFilter { request =>
    if RPCDispatcher.acceptsBinaryStream(request) then request.withAcceptEventStream
    else request
  }
  .newAsyncClient
```

### Generated clients

The return type tells the [generated](#generating-a-client) `AsyncClient` which call to make:

```scala reset
trait ChatApi:
  def listConversations(): Rx[Seq[Conversation]] // call: one value
  def streamReply(prompt: String): RxStream[String] // stream: every value
```

A hand-written client picks `call` or `stream` itself.

The [uni-harness example](https://github.com/wvlet/uni/tree/main/examples/uni-harness) streams chat
replies this way, in Electron and in the browser.

## RPC status codes

`ServiceStatus` (in `wvlet.uni.http`) has error codes grouped by category. RPC, Electron IPC, and MCP servers share these statuses.

| Category | HTTP Status | Retryable | Description |
|----------|-------------|-----------|-------------|
| `SUCCESS` (S) | 2xx | — | Request completed successfully |
| `USER_ERROR` (U) | 4xx, or 501 for `UNIMPLEMENTED_U8` | No | Client error |
| `INTERNAL_ERROR` (I) | 5xx | Yes | Server error |
| `RESOURCE_EXHAUSTED` (R) | 429 | Yes (with backoff) | Rate/quota limits exceeded |

### Common status codes

```scala
import wvlet.uni.http.ServiceStatus

// User errors (not retryable)
ServiceStatus.INVALID_REQUEST_U1     // 400 - Malformed request
ServiceStatus.INVALID_ARGUMENT_U2    // 400 - Bad parameter values
ServiceStatus.NOT_FOUND_U5           // 404 - Resource not found
ServiceStatus.ALREADY_EXISTS_U6      // 409 - Resource already exists
ServiceStatus.UNAUTHENTICATED_U13    // 401 - Authentication required
ServiceStatus.PERMISSION_DENIED_U14  // 403 - Forbidden

// Server errors (retryable)
ServiceStatus.INTERNAL_ERROR_I0      // 500 - Generic server error
ServiceStatus.UNAVAILABLE_I2         // 503 - Service unavailable
ServiceStatus.TIMEOUT_I3             // 504 - Timeout

// Resource errors (retry with backoff)
ServiceStatus.EXCEEDED_RATE_LIMIT_R2 // 429 - Rate limited
```

## Error handling

### Throwing RPC errors

```scala reset
import wvlet.uni.http.{ServiceException, ServiceStatus}

// In the implementation of the service
def getUser(id: Long): User =
  if id <= 0 then
    throw ServiceStatus.INVALID_ARGUMENT_U2
      .newException(s"Invalid user id: ${id}")
  User(id, "Alice", "alice@example.com")
```

### ServiceException

`ServiceException` carries a status code and serializes to JSON or MessagePack:

```scala
val ex = ServiceStatus.NOT_FOUND_U5.newException("User not found")

// Serialize
val json: String = ex.toJson
val response = ex.toResponse  // HTTP response with status header

// Deserialize
val recovered = ServiceException.fromJson(json)
val fromResp  = ServiceException.fromResponse(response)

// Application-specific error codes
val appEx = ServiceStatus.USER_ERROR_U0
  .newException("Insufficient balance", appErrorCode = Some(1001))
```

### Stack traces

Error responses carry no stack trace by default, so a client sees only the status, the message, and `appErrorCode`. The server logs unexpected exceptions with their stack traces.

For development, create the handler or dispatcher with `withDetailedErrors(true)` to add the server-side stack trace as a `stackTrace` array, in the same shape as Airframe RPC:

```scala
val dispatcher = RPCDispatcher(router).withDetailedErrors(true) // development only
```

Electron IPC (`ElectronRPCServer`) has no such switch and never sends stack traces.

In detailed mode, `UNAUTHENTICATED_U13` and `PERMISSION_DENIED_U14` errors still omit stack traces. So does an exception marked with `noStackTrace`:

```scala
throw ServiceStatus.INVALID_ARGUMENT_U2.newException("Invalid input").noStackTrace
```

Without detailed errors, other exceptions from a handler become `INTERNAL_ERROR_I0` with the message `Internal error` and no stack trace. On the client, `ServiceException.fromJson`, `fromMsgPack`, and `fromResponse` restore the frames when the body has a `stackTrace` field.

## Tips

- Don't overload methods in an RPC trait. The router rejects overloaded method names.
- Use specific status codes, such as `NOT_FOUND_U5`, rather than `USER_ERROR_U0`.
- Keep service traits in a shared module, so the client and the server use the same trait.
- Return `Rx[T]` from methods that wait on I/O, so they don't block server threads.
- Give a new parameter a default value, so older clients keep working.
