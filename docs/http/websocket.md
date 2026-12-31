# WebSocket client

`Http.webSocketClient` connects to `ws://` and `wss://` endpoints from the JVM,
Scala.js, and Scala Native. It uses the same `WebSocketHandler` and
`WebSocketContext` as [server-side WebSocket](./server#websocket) routes, so
handler code looks the same on both ends.

## Connecting

`Http.webSocketClient` returns the platform's `WebSocketClient`. Call `connect`
with the URL and a handler. It returns an `Rx[WebSocketContext]` that emits the
open context when the handshake completes, or fails with the handshake error:

```scala
import wvlet.uni.http.{Http, WebSocketContext, WebSocketHandler}

val handler = new WebSocketHandler:
  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    println(s"received: ${message}")

Http.webSocketClient
  .connect("ws://localhost:8080/ws/echo", handler)
  .subscribe { ctx =>
    ctx.send("hello")     // connection is open here
  }
```

The handler's `onOpen(ctx)` fires for the same event, so you can also send the
first message there.

## Connect timeout

A connect that doesn't finish within 30 seconds fails with an `HttpException`
whose `errorCode` is `HttpErrorCode.ConnectionTimeout`. The limit covers the TCP
connect and the upgrade response together. Set another limit, or none, on the
client:

```scala
Http.webSocketClient.withConnectTimeoutMillis(10000).connect(url, handler)
Http.webSocketClient.noConnectTimeout().connect(url, handler)
```

## Upgrade headers

To authenticate, pass a `Request` instead of a URL. Its headers go on the HTTP
upgrade, and `ctx.request` returns it:

```scala
import wvlet.uni.http.{Http, Request}

val request = Request
  .get("wss://api.example.com/v1/realtime")
  .addHeader("Authorization", s"Bearer ${token}")

Http.webSocketClient.connect(request, handler)
```

Headers that the handshake sets itself (`Host`, `Upgrade`, `Connection`, and
`Sec-WebSocket-*`) fail the connect with an `IllegalArgumentException`.

::: warning Browsers can't send upgrade headers
The browser `WebSocket` API cannot set headers, so in a browser a request with
headers fails the connect. Pass a short-lived token in the URL query instead.
Node.js 22 or later, the JVM, and Scala Native send the headers.
:::

## Handler callbacks

The client implements the same `WebSocketHandler` as the server. Every callback
has a no-op default, so override only what you need:

| Callback | When it fires |
|----------|---------------|
| `onOpen(ctx)` | the handshake completed |
| `onTextMessage(ctx, message)` | a text message arrived |
| `onBinaryMessage(ctx, message)` | a binary message arrived (`Array[Byte]`) |
| `onClose(ctx)` | the connection closed. Fires exactly once |
| `onClose(ctx, statusCode, reason)` | the same event, with the [close status](#close-status). The default calls `onClose(ctx)` |
| `onError(ctx, e)` | a **handler callback** threw |

::: tip Errors and close
Transport and protocol failures call `onClose`, not `onError`. `onError` reports
exceptions thrown inside your own callbacks. A failure before the connection
opens fails the `Rx` that `connect` returns.
:::

## Sending and closing

The `WebSocketContext` controls the connection. Its `send` and `close` methods
are safe to call from any thread:

```scala
ctx.request                       // the original HTTP upgrade Request
ctx.send("hello")                 // text frame
ctx.send(Array[Byte](1, 2, 3))    // binary frame
ctx.close()                       // normal closure (1000)
ctx.close(1001, "going away")     // close with a status code and reason
```

A reason longer than 123 UTF-8 bytes, the limit for a close frame, is cut to
fit. A code that a close frame may not carry, such as 1005 or a code outside
1000 to 4999, is sent as 1011. The Scala.js client can send only 1000 and 3000
to 4999, so it sends other codes as 1000.

## Close status

Override `onClose(ctx, statusCode, reason)` to see why a connection closed:

```scala reset
val handler = new WebSocketHandler:
  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    if statusCode == 4401 then println("not signed in")
```

The status is that of the first close frame sent or received. It is 1006 when
the connection ended without a close frame, and 1013 ("try again later") when
this side dropped a peer that stopped reading.

Besides the standard 1002, 1007, 1009, and 1011, a Uni server sends these codes on its own:

| Code | Meaning |
|------|---------|
| 4000 + HTTP status (4401, 4403, …) | The route filter rejected the upgrade, on a route with [readable rejections](./server#readable-rejections) |
| 4502 | A [relay](#relaying-a-session) couldn't reach its upstream |
| 4504 | A relay's upstream didn't complete its connect within the client's [connect timeout](#connect-timeout) |
| 4900–4999 | A relay's upstream closed with a code the client can't be given, such as 1011 (4911) |
| 1013 | A peer stopped reading, or a relay's pre-open queue overflowed |

A browser reports a close during the handshake as 1006. A client that closes on
its own while connecting should treat that 1006 as a normal close.

## Relaying a session

`WebSocketRelay` is a server handler that relays one client session to an
upstream WebSocket server, with text and binary frames in both directions.
Register its `newHandler()` as a route's handler. For a full server, see
[Relaying to an upstream](./server#relaying-to-an-upstream).

```scala
import wvlet.uni.http.{Request, WebSocketRelay}

val relay = WebSocketRelay(
  Request.get("wss://api.example.com/v1/realtime").withBearerToken(apiKey)
)
  .withMaxPendingBytes(1024 * 1024)  // queue for client frames until the upstream opens
  .withStatsReporter(stats => println(stats))
```

| Event | What the relay does |
|-------|---------------------|
| Client frames before the upstream opens | Queued in order, up to `maxPendingBytes` (1 MiB by default). Past the limit, the client is closed with 1013 |
| Upstream connect or handshake fails | The client is closed with 4502, reason `upstream status 401` when the upstream answered with a status (JVM and Native), else `upstream connect failed` |
| Upstream connect or handshake times out | The client is closed with 4504, reason `upstream connect timed out`, after the relay's `WebSocketClient` [connect timeout](#connect-timeout) (30 s by default) |
| Client closes | The upstream is closed with the same code and reason. A dropped client (1006) closes it with 1001 |
| Upstream closes with 1000, 1001, or 3000–4999 | The client is closed with the same code |
| Upstream closes with another code | 1002–1099 map to 4902–4999 (1006 becomes 4906, 1011 becomes 4911). Other codes map to 4900 |
| An error on either side | That side is closed with 1011, which closes the other |

When the client connection closes, the stats reporter gets one
`WebSocketRelayStats` for the session:

| Field | Meaning |
|-------|---------|
| `durationMillis` | Wall-clock time from the client's open to its close, for example for per-minute audio billing |
| `framesToUpstream`, `bytesToUpstream` | Client frames sent to the upstream, and their payload bytes |
| `framesToClient`, `bytesToClient` | Upstream frames sent to the client |
| `statusCode`, `reason` | The close status of the side that closed first, as it reported it (the upstream's own code, before mapping) |
| `closedBy` | `WebSocketRelaySide.Client`, `Upstream`, or `Relay` (connect failure or queue overflow) |

The relay does not authenticate or bill. Authenticate the client in the route
filter, and meter from the stats.

## Slow peers

The client and server drop a peer that stops reading:

| Backend | Limit | Then |
|---------|-------|------|
| JVM client (`java.net.http`), Netty server, Node server | 16 MiB of queued sends | the connection is dropped, and `onClose` reports 1013 |
| Native client, built-in JVM server, Native server | a send that makes no progress for 30 s | the connection is dropped, and `onClose` reports 1013 |

## Heartbeat (ping/pong)

A client-side ping and pong heartbeat detects a dead idle connection. It is off
by default. To turn it on, pass a ping interval in milliseconds as the third
argument to `connect`:

```scala
// Ping an idle connection every 30s; close it if the peer stops responding.
Http.webSocketClient.connect("wss://example.com/ws", handler, pingIntervalMillis = 30000)
```

After an idle interval, the client sends a `Ping`. If the next interval is still
idle and the ping has no answer, the client closes the connection with status
`1011` ("ping timeout"). Any inbound frame clears a pending ping.

::: warning Not available on Scala.js
The global `WebSocket` API of browsers and Node.js cannot send protocol pings, so
Scala.js ignores `pingIntervalMillis`. In the browser, send keepalive messages
from your application instead.
:::

## Platform support

| Platform | Backend | Transport | Notes |
|----------|---------|-----------|-------|
| **JVM** | `JavaWebSocketClient` | `java.net.http.WebSocket` (Java 11+) | `ws://` and `wss://`, with heartbeat |
| **Scala.js** | `JSWebSocketClient` | global `WebSocket` | browsers or Node.js 22 or later. `pingIntervalMillis` is ignored |
| **Scala Native** | `NativeWebSocketClient` | raw POSIX socket | `ws://` only, without TLS. The host must be an IPv4 address or `localhost`, without DNS. Max frame 1 MB |

`Http.webSocketClient` picks the backend for the platform.

## See also

- [Server-side WebSocket](./server#websocket): register `WebSocketHandler`
  routes, readable rejections, and relays on any Uni server.
- [Server-Sent Events](./sse): one-way streaming from server to client, when you
  don't need a two-way channel.
