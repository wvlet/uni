# 10. Typed RPC

In Chapter 9 both ends of the call wrote out the contract by hand: the
server picked the path `/users/:id` and shaped the JSON; the client typed
the same path and parsed the same JSON back. Nothing connects those two
copies. Rename a field on the server and the client keeps compiling — and
breaks at runtime, in production, against the one response you didn't
test.

RPC closes that gap. You write the contract *once*, as a Scala trait, and
both sides are checked against it by the compiler.

## Define the contract once

The API is an ordinary trait. The server implements it; the client will
call it.

```scala
import wvlet.uni.weaver.Weaver

case class User(id: Long, name: String, email: String) derives Weaver

trait UserService:
  def getUser(id: Long): User
  def createUser(name: String, email: String): User

class UserServiceImpl extends UserService:
  def getUser(id: Long): User =
    User(id, "Alice", "alice@example.com")
  def createUser(name: String, email: String): User =
    User(1L, name, email)
```

There is no annotation on the methods, no per-endpoint glue. `getUser` is
a normal method; RPC will turn it into a network call without you
describing the wire shape.

## Serve it

`RPCRouter.of[UserService]` reads the trait at compile time and builds
the routes, and `withRPCHandler` serves that router over HTTP:

```scala
import wvlet.uni.http.rpc.RPCRouter
import wvlet.uni.http.Http

val router = RPCRouter.of[UserService](UserServiceImpl())

Http
  .server
  .withPort(8080)
  .withRPCHandler(router)
  .start { server =>
    println(s"listening on ${server.localPort}")
    server.awaitTermination()
  }
```

Each method becomes a `POST /{serviceName}/{methodName}` endpoint, where
the service name is the full name of the trait, including its package. You
never chose those paths — they fall out of the trait, which is the point:
there is no path for the client and server to disagree about.

```text
                  trait UserService          ← the one contract
                 ╱                 ╲
     RPCRouter.of[T](impl)      generated client
         (server side)            (caller side)
                 ╲                 ╱
       POST /com.example.UserService/getUser
                (JSON on the wire)
```

## Call it like a local method

On the client side, the `sbt-uni` plugin generates a typed client from
the *same* trait (see [client generation](/http/rpc#generating-a-client)
for the build setup). Calling a remote method then looks like calling a
local one:

```scala
import wvlet.uni.http.Http
import com.example.client.UserServiceClient

val client = UserServiceClient.SyncClient(
  Http.client.withBaseUri("http://localhost:8080").newSyncClient
)

val user: User = client.getUser(42)   // a network round-trip, fully typed
```

`client.getUser(42)` is checked by the compiler against `UserService`.
Pass a `String` where the trait wants a `Long`, or rename `getUser` on
the server, and the *client* stops compiling — the failure moves from a
2 a.m. production page to your build. That is the entire value
proposition: the contract is one artifact, and a violation is a compile
error.

## What crosses the wire

Arguments and return values are serialized with [Weaver](./ch06-00-data),
which you met in Chapter 6. RPC finds the codec from the type, so
`derives Weaver` isn't required here; it lets you use the same class with
`Weaver.toJson` directly. Over the wire, a call is a JSON request and a
JSON response, so you can read it with ordinary HTTP tools when you debug.
Methods that stream their results send each value as MessagePack instead.
The encoding is an internal detail you mostly never see.

Errors cross the boundary as data too. When the server throws a
`ServiceException`, the response carries its structured `ServiceStatus` — a
typed code like `NOT_FOUND_U5` or `INVALID_ARGUMENT_U2`. The client call
fails with an `HttpException`, and `ServiceException.fromResponse` reads the
typed status from it, so you don't have to interpret a bare HTTP number:

```scala
import wvlet.uni.http.{HttpException, ServiceException}

try client.getUser(42)
catch
  case e: HttpException if e.response.isDefined =>
    val status = ServiceException.fromResponse(e.response.get).status
    println(s"The call failed with ${status}")
```

For an error that is worth retrying, the HTTP client retries first and then
fails with an `HttpMaxRetryException`. The [RPC reference](/http/rpc#rpc-status-codes)
lists the status categories.

## When RPC, when REST

RPC is the right tool when **you own both ends** — two of your own
services, or your frontend and backend, evolving together. The shared
trait is a feature: it keeps them in lockstep.

It is the *wrong* tool when the other end is not yours to recompile. A
public API consumed by third parties, a webhook, anything that must speak
a stable, language-neutral contract — that wants plain
[HTTP/REST](./ch09-00-http), where the wire format *is* the interface and
no client needs your trait. Use RPC inside your system; use REST at its
public edge.

## What you have, what comes next

You can now connect two services without hand-written glue:

- **A trait is the contract** — implemented on the server, generated into
  a client, checked by the compiler on both sides.
- **`RPCRouter.of[T](impl)` + `withRPCHandler`** serves it;
  **`sbt-uni`** generates the typed client.
- Payloads ride **Weaver** as JSON; errors carry a typed
  **`ServiceStatus`**.
- Reach for RPC when you own both ends, REST at the public edge.

That closes Part V. Next, [Part VI](./ch11-00-cross-platform) steps back
to the property that has been quietly true this whole time: nearly
everything you've written runs on three different runtimes from one
codebase.

[← 9. HTTP Clients and Servers](./ch09-00-http) | [Next → 11. One Codebase, Three Runtimes](./ch11-00-cross-platform)
