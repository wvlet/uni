# Binary frames for streaming RPC

PR 2 of [Streaming RPC with backpressure](2026-12-22-streaming-rpc-backpressure.md).

## Goals

- A streaming RPC method can send large binary values, such as batches of log records, at about their own size.
- Once both sides are upgraded, a client can always tell a finished stream from a cut one. A log follower must not take a dropped connection for the end of the log.
- RPC services, their callers, and generated clients don't change. Old and new versions keep working together.

## Background

- **Today each value is one Server-Sent Event holding JSON.** Measured on this branch with random bytes:
  - `Array[Byte]` becomes a JSON array of numbers, 3.65 times its size.
  - A 280,000-byte value arrives. A 290,000-byte value fails, because the client rejects an SSE line over 1 MiB.
- **SSE has no end marker.** The client relies on the transport to report a cut. Netty and Node.js also end the response normally when a source fails outside the RPC layer.
- **Older servers read only the first media type in `Accept`.** A client that sends `text/event-stream, <new type>` gets SSE from them.
- **Servers can stream only SSE.** `Response` has a stream of events but no stream of bytes.
- **`Array[Byte]` is packed as numbers in MessagePack too**, although the reader already accepts raw binary. JSON output is made from the MessagePack form, so changing it everywhere would also change JSON.
- **The main consumer is log shipping**, still in the backlog. Its followers read from a server they may not trust.

## Design

Lane: Standard. It adds public API and a wire format.

### What the user sees

- A service author returns `RxStream[Array[Byte]]`, or a case class with an `Array[Byte]` field. The client calls `rpc.stream` as before.
- After both sides upgrade, streams use binary frames. There is nothing to turn on.
- A stream that is cut fails with an `HttpException` on every platform, so a follower has one error to catch. Today the JVM and fetch clients pass on their own I/O errors. The follower then calls again with its last offset.
- To go back to SSE, for example behind a proxy that holds binary responses back, set an `HttpClientConfig.requestFilter` that sends only `Accept: text/event-stream`. The docs will show it.
- `curl` with `Accept: text/event-stream` still shows readable SSE.

### Wire format

- The media type is `application/x-uni-rpc-stream`. An incompatible change gets a new name.
- A frame is a 1-byte kind, a 4-byte big-endian length, and the payload. There are three kinds:

  | Kind | Payload |
  | --- | --- |
  | Value | One value in MessagePack, with `Array[Byte]` as raw binary |
  | Error | The same JSON as an RPC error response; ends the stream |
  | End | Empty; ends the stream |

- A body that stops without an error or end frame fails the call. So does an unknown kind, or data after the last frame.

### Negotiation

- The client sends `Accept: text/event-stream, application/x-uni-rpc-stream` and reads whichever format the response's `Content-Type` names.

  | Client | Server | Format |
  | --- | --- | --- |
  | New | New | Binary frames |
  | New | Old | SSE |
  | Old | New | SSE |

- With an old server, a stream keeps the limits of SSE: no end marker, and values up to about 280 KB. Log shipping needs both sides upgraded.
- **All streaming calls use binary frames**, not only those with binary values, so every stream gets the end frame.
- Electron IPC keeps SSE, since its messages carry text. Its server ignores the new type.

### Limits on the client

- `HttpClientConfig.maxStreamValueBytes`, 16 MiB by default, bounds one frame. A larger one fails the call before its payload is read, and the error names the setting.
- A declared length reserves no memory: the buffer grows only as bytes arrive.

### New public API

- `Response.byteStream(chunks: Rx[Array[Byte]], contentType)` and the field `Response.chunks`: a streamed response body of any type, on all four servers.
  - It shares the write path of SSE, so slow clients, disconnects, `stop()`, stream limits, access logs, and telemetry behave as they do since PR 1. Node.js still doesn't wait for slow clients.
  - If the source fails, the server closes the connection without ending the body, so the client sees a failure. SSE keeps today's behavior.
- `HttpAsyncClient.sendStreaming(request, onResponse)`: streams a body and reports its status and headers first. The client needs the `Content-Type` before it can choose a parser. Custom `HttpAsyncClient`s still compile: the default implementation buffers the body, as in `HttpAsyncChannel`.
- `WeaverConfig.withPackBytesAsBinary(true)`: packs `Array[Byte]` as raw binary. It is off by default, so stored data and JSON don't change.

### Tests

- The slow-client and disconnect tests of PR 1 also run with binary frames on the JVM, Netty, and Native servers.
- Others cover old and new peers in both directions, cut streams, oversized and forged frames, a fuzz test that splits frames at any byte, and Node.js.

### Out of scope

- Pause and resume on Scala.js, client-to-server streams, automatic resume, and compression of streamed bodies.
- Binary arguments and unary results, which stay JSON.

## Alternatives and Why Not?

- **Use binary frames only when the result type contains `Array[Byte]`.** Text streams would stay readable in browser developer tools, but they would have no end frame, and the format would depend on the type.
- **Base64 inside SSE.** It works through every proxy that knows SSE, but costs 33% more, needs a larger line limit, and has no end marker.
- **Raise the SSE line limit.** The data stays 3.65 times larger.
- **gRPC framing.** It reports the end in HTTP trailers, which the browser's fetch can't read, and it needs HTTP/2.
- **Always pack `Array[Byte]` as binary.** Simpler, but it changes the bytes of data that applications already store.
- **Reuse `maxResponseBytes` for the limit.** Object storage uses it to size range reads, so raising it for a stream would change those too.

## Risks

- A proxy may buffer an unknown media type where it passes SSE through. Responses carry `Cache-Control: no-cache`, and the way back to SSE is above.
- `Response` gets a fifth field, so code that matches on all its fields must change.
- A custom server filter that wraps `Response.events` no longer sees RPC streams from new clients. It must wrap `Response.chunks` too, as Uni's access log and telemetry filters will.
- A custom `HttpAsyncClient` that changes only `sendSSE` no longer affects RPC streams, which use `sendStreaming`.
- Code that runs `RPCDispatcher` over its own transport must forward `Response.chunks`, or remove the new type from `Accept` as the Electron server does.
