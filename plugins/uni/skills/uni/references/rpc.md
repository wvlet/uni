# Typed RPC

Define the API as a Scala trait, serve it with `RPCRouter`, and call it with a
client generated from the same trait. Arguments and results go through Weaver,
so case classes, `Option`, `Seq`, and `Map` work without codecs.

Full reference: https://wvlet.org/uni/http/rpc.md

## 1. Service trait (shared module)

Keep the trait and its case classes in a module both server and client depend
on. Each public method becomes `POST /<package>.<TraitName>/<methodName>` (e.g.
`/example.api.UserService/getUser`) with a JSON body
`{"request": {<param>: <value>, ...}}`.

```scala
package example.api

import wvlet.uni.rx.Rx

case class User(id: Long, name: String)

trait UserService:
  def getUser(id: Long): User
  def createUser(name: String): User
  def listUsers(limit: Int = 10): Seq[User] // default values keep old clients working
  def findUserAsync(id: Long): Rx[User]     // Rx[T] for non-blocking handlers
```

Rules:
- No overloaded method names; `RPCRouter.of` rejects them.
- Pass the trait as the type argument: `RPCRouter.of[UserService](impl)`. It sets
  the route prefix (`/<trait FQCN>/<method>`); an inferred impl type gives other
  paths than `RPCClient.of[UserService]` calls, so every call returns 404.
- Annotate in-process helpers with `@rpcIgnore` (`wvlet.uni.http.rpc.rpcIgnore`)
  to keep them out of the endpoints.
- To change the JSON format (discriminator field, omitted `None` fields), use
  `RPCRouter.of[Api](impl).withWeaverConfig(config)` and the same config on
  `RPCClient.of[Api].withWeaverConfig(config)`. MCP tools of the router follow it.
- Methods inherited from `LogSupport`, `scala.*`, or `java.*` are never exposed.

## 2. Implementation and errors

Throw `ServiceException` via a `ServiceStatus` code. The client receives the same status.

```scala
import wvlet.uni.http.ServiceStatus
import wvlet.uni.rx.Rx

class UserServiceImpl extends UserService:
  private var users = Map(1L -> User(1L, "alice"))

  def getUser(id: Long): User =
    users.getOrElse(id, throw ServiceStatus.NOT_FOUND_U5.newException(s"user ${id} not found"))

  def createUser(name: String): User =
    if name.isEmpty then throw ServiceStatus.INVALID_ARGUMENT_U2.newException("name is empty")
    val u = User(users.size + 1L, name)
    users += u.id -> u
    u

  def listUsers(limit: Int): Seq[User] = users.values.take(limit).toSeq
  def findUserAsync(id: Long): Rx[User] = Rx.single(getUser(id))
```

Common codes: `INVALID_REQUEST_U1` (400), `INVALID_ARGUMENT_U2` (400),
`NOT_FOUND_U5` (404), `ALREADY_EXISTS_U6` (409), `UNAUTHENTICATED_U13` (401),
`PERMISSION_DENIED_U14` (403), `INTERNAL_ERROR_I0` (500), `UNAVAILABLE_I2` (503),
`EXCEEDED_RATE_LIMIT_R2` (429). Error bodies carry no stack trace unless the
dispatcher uses `.withDetailedErrors(true)` (development only; auth errors and
`.noStackTrace` exceptions still omit it). Other exceptions become
`INTERNAL_ERROR_I0` with no message.

## 3. Serve it

Every platform, with `uni` alone (on the JVM, the built-in server needs JDK 24+;
`uni-netty` on the classpath serves the same code on Netty):

```scala
import wvlet.uni.http.Http
import wvlet.uni.http.rpc.RPCRouter

@main def server(): Unit =
  val router = RPCRouter.of[UserService](UserServiceImpl())
  Http
    .server
    .withPort(8080)
    .withRPCHandler(router)
    .start { server =>
      server.awaitTermination()
    }
```

`withRPCHandler(router)` is short for `withRxHandler(RPCHandler(router))`. Use
`RPCHandler(router)` to set `.withDetailedErrors(true)` or to combine it with other
handlers. The dispatcher it wraps also works as a handler function:

```scala
import wvlet.uni.http.Http
import wvlet.uni.http.rpc.{RPCDispatcher, RPCRouter}

val dispatcher = RPCDispatcher(RPCRouter.of[UserService](UserServiceImpl()))
Http.server.withPort(8080).withRxHandler(dispatcher.dispatch).start()
```

## 4. Generated client (sbt-uni)

```scala sbt
// project/plugins.sbt — same version as the uni library
addSbtPlugin("org.wvlet.uni" % "sbt-uni" % "<version>")

// build.sbt
lazy val api = project
  .settings(libraryDependencies += "org.wvlet.uni" %% "uni" % "<version>")

lazy val app = project
  .enablePlugins(UniPlugin)
  .dependsOn(api)
  .settings(
    // "<trait FQN>:<sync|async|both|rpc>[:<target package>]"; rpc = sync
    uniHttpClients := Seq("example.api.UserService:both:example.client")
  )
```

`compile` generates `object UserServiceClient` with `SyncClient` (methods
return the declared types, `A` for `Rx[A]`) and `AsyncClient` (methods return
`Rx[...]`). sbt-uni runs the generator from the app's own uni, in a forked JVM:

```scala
import wvlet.uni.http.Http
import example.client.UserServiceClient

val client = UserServiceClient.SyncClient(
  Http.client.withBaseUri("http://localhost:8080").newSyncClient
)
val user: User = client.getUser(1)
```

A failed call throws the HTTP client's exception, not `ServiceException`: a 4xx
status throws `HttpException`, and a 5xx status (retried first) throws
`HttpMaxRetryException`. Both carry the response; restore the server's
`ServiceException` from it:

```scala
import wvlet.uni.http.HttpException
import wvlet.uni.http.{ServiceException, ServiceStatus}

try client.getUser(99)
catch
  case e: HttpException if e.response.isDefined =>
    val rpcError = ServiceException.fromResponse(e.response.get)
    rpcError.status shouldBe ServiceStatus.NOT_FOUND_U5 // or match on it
```

## Without codegen

In a single-module project, write the client by hand with `RPCClient`, the same
runtime the generated client calls. `newSyncClient(http)` (or `newAsyncClient`) binds the
HTTP client once, and `call` takes the method name and its arguments in order:

```scala
import wvlet.uni.http.{Http, HttpSyncClient}
import wvlet.uni.http.rpc.RPCClient

class UserServiceClient(http: HttpSyncClient) extends UserService:
  private val rpc = RPCClient.of[UserService].newSyncClient(http)
  def getUser(id: Long): User           = rpc.call("getUser", id)
  def createUser(name: String): User    = rpc.call("createUser", name)
  def listUsers(limit: Int): Seq[User]  = rpc.call("listUsers", limit)
  def findUserAsync(id: Long): Rx[User] = Rx.single(getUser(id))
```

## Streaming results

A method that returns `RxStream[A]` (`wvlet.uni.rx.RxStream`, an `Rx` subtype)
emits many values (tokens, progress, log lines). Call it with `stream` instead of
`call` to receive each value as the server emits it. Values travel in binary frames,
with `Array[Byte]` as raw bytes; a client that accepts only `text/event-stream` (curl,
older versions) gets one SSE `data:` event with JSON per value. A plain `call` still gets the first value only. Build the result with
`RxStream(rx)`; operators like `map` return a plain `Rx`, so wrap the finished chain.

```scala reset
import wvlet.uni.http.{Http, HttpAsyncClient}
import wvlet.uni.http.rpc.{RPCClient, RPCRouter}
import wvlet.uni.rx.{Rx, RxStream}

trait TokenApi:
  def streamReply(prompt: String): RxStream[String]

class TokenApiImpl extends TokenApi:
  def streamReply(prompt: String): RxStream[String] =
    RxStream(Rx.fromSeq(Seq("Hello", ", ", prompt)))

val router = RPCRouter.of[TokenApi](TokenApiImpl())

def printReply(http: HttpAsyncClient): Unit =
  val rpc = RPCClient.of[TokenApi].newAsyncClient(http)
  rpc.stream[String]("streamReply", "Uni").run(token => print(token))
```

- A failure before the method returns fails the `Rx` with an `HttpException`, as
  for `call`. A failure mid-stream fails the `Rx` with the server's
  `ServiceException`, and a cut connection fails it with an `HttpException`.
- One streamed value may take up to 16 MiB; change it with
  `Http.client.withMaxStreamValueBytes(bytes)`.
- Streaming calls are never retried.
- For a result larger than memory, return `RxStream(Rx.fromResource(open)(read))` or
  `RxStream(Rx.fromIterator(it))`: every server reads the next element only when the
  client keeps up. On the client, do asynchronous work per value in `parFlatMap(n)`,
  which reads on when one of its `n` streams ends.
- Cancelling the `Rx` (unsubscribe, `take(n)`) stops the server stream over HTTP
  (fetch, JVM, and Native clients) and Electron IPC.
- Streams over HTTP (JVM, Node, and Native servers; fetch, JVM, and Native
  clients) and over Electron IPC when the preload bridge exposes `stream` (see
  `electron.md`).
- sbt-uni's generated `AsyncClient` calls `stream` for `RxStream[A]` methods and
  `call` for `Rx[A]` ones; `SyncClient` leaves `RxStream` methods out.

```scala reset
import wvlet.uni.rx.{Rx, RxStream}

trait ChatApi:
  def title(id: String): Rx[String] // generated: call
  def streamReply(prompt: String): RxStream[String] // generated: stream
```
