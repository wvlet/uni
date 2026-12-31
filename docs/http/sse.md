# Server-Sent Events

Server-Sent Events (SSE) stream events from a server to a client over HTTP. Use `ServerSentEvent` to build events and `ServerSentEventParser` to read an SSE stream.

## ServerSentEvent model

```scala
import wvlet.uni.http.ServerSentEvent

// Simple data event
val event = ServerSentEvent.data("Hello, world!")

// Event with type and ID
val typed = ServerSentEvent
  .data("user logged in")
  .withEvent("login")
  .withId("evt-001")

// Set reconnection interval (milliseconds)
val withRetry = ServerSentEvent
  .data("status update")
  .withRetry(5000)
```

### Fields

| Field | Type | Description |
|-------|------|-------------|
| `data` | `String` | Event payload, empty by default. May span several lines. |
| `event` | `Option[String]` | Event type |
| `id` | `Option[String]` | Event identifier for resumption |
| `retry` | `Option[Long]` | Reconnection time in milliseconds |

### Wire format

`toContent` converts an event to the SSE wire format:

```scala reset
val event = ServerSentEvent
  .data("line1\nline2")
  .withId("123")
  .withEvent("update")
  .withRetry(5000)

println(event.toContent)
// id: 123
// event: update
// retry: 5000
// data: line1
// data: line2
//
```

`toContent` writes each line of the data as its own `data:` line, as the SSE specification requires.

### Builder methods

Each field has `withXXX` and, for optional fields, `noXXX` methods:

```scala reset
val event = ServerSentEvent.data("payload")
  .withId("id-1")       // Set id
  .withEvent("type")    // Set event type
  .withRetry(3000)      // Set retry interval
  .withData("new data") // Replace data

// Remove optional fields
event.noId
event.noEvent
event.noRetry
```

## Parsing SSE streams

`ServerSentEventParser` parses the SSE wire format into `ServerSentEvent` objects.

### One-shot parsing

```scala
import wvlet.uni.http.ServerSentEventParser

val raw = """id: 1
event: update
data: hello

data: world

"""

val events = ServerSentEventParser.parse(raw)
// Seq(
//   ServerSentEvent(id = Some("1"), event = Some("update"), data = "hello"),
//   ServerSentEvent(id = Some("1"), data = "world") // the last id carries over
// )
```

### Incremental parsing

For streaming data, create a parser and feed chunks as they arrive:

```scala
import wvlet.uni.http.ServerSentEventParser

val parser = ServerSentEventParser()

// Feed partial data — returns complete events found so far
val events1 = parser.feed("data: hel")   // Seq() — incomplete
val events2 = parser.feed("lo\n\n")      // Seq(ServerSentEvent(data = "hello"))

// Feed more data
val events3 = parser.feed("data: world\n\n")

// Flush at end of stream to emit any pending event
val last: Option[ServerSentEvent] = parser.flush()

// Reset to reuse the parser
parser.reset()
```

The parser skips comments (lines that start with `:`) and unknown fields, and reads multi-line `data:` fields.

## Tips

- Set `id` on events of a resumable stream. A browser's `EventSource` sends `Last-Event-ID` to resume after a disconnect.
- Use `event` types to send several kinds of messages on one stream.
- SSE is text. For binary data, use [`Response.byteStream`](./server#streaming-response-bodies).

To stream the results of an RPC method, see [Streaming results](./rpc#streaming-results).
