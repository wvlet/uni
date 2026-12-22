# Streaming RPC with backpressure

## Goals

- A streaming RPC method can send more data than fits in memory. When the client reads slowly, the server method waits.
- Large binary values (log segments, pages) travel as bytes, not as JSON.
- Ship as separate PRs. The first one, backpressure on the JVM and Native servers, is useful alone.

## Background

- **RPC is no longer unary.** `RxStream[A]` methods, generated stream calls, and cancellation already work on the JVM, Scala.js, and Native. Each value is one Server-Sent Event holding JSON.
- **What happens today when the client is slow** (from reading the code, not measured yet):

  | Part | Behavior |
  | --- | --- |
  | JVM built-in server, Native server | Bounded: a write blocks the thread that emits the value |
  | Netty server | Unbounded: writes are queued without checking whether the channel is writable |
  | Node.js server | Unbounded: the result of `res.write` is ignored |
  | JVM and Native clients | Bounded: at most 64 unread chunks, if the subscriber does its work synchronously |
  | Fetch client (browser, Node.js) | Reads the next chunk once the subscriber returns, so asynchronous work piles up |

- **A disconnect doesn't stop a source that emits synchronously.** On the JVM built-in, Native, and Netty servers, the cancel handle exists only after such a source has emitted everything. An endless one keeps running after its client is gone, and holds its streaming slot.
- **No Rx source reads an iterator lazily.** `Rx.fromSeq` copies its input to a `List` first. `Rx.fromSeq(0 until n).map(readChunk)` works when the number of chunks is known, but nothing closes the file afterwards.
- **Binary data is expensive.** `Array[Byte]` is encoded as a JSON array of numbers, about 3.6 times its size. The client rejects an SSE line over 1 MiB, so a chunk of about 290 KB or more fails.
- **What the consumers need:**
  - Wvlet's worker exchange has shipped on its own HTTP long-poll protocol. Its producers never wait: they spill to disk. It needs nothing from this work.
  - Log shipping is still in the backlog, and is the main consumer. It needs ordered delivery, bounded memory on the leader, and binary batches. A follower can resume by passing its last offset as a method argument, and acknowledge with an ordinary unary call.

## Design

Lane: Standard. It adds public API and changes how two server backends deliver streams.

### PR 1: backpressure on the JVM and Native servers (this PR)

- **User flow:** a service author returns `RxStream(Rx.fromResource(log.open(offset))(_.batches))`. The server reads the next batch only after it has written the previous one. The client code doesn't change. If the client disconnects or cancels, the server stops reading and closes the log.
- **Two new sources,** which read one element at a time, once per subscription:
  - `Rx.fromIterator[A](it: => Iterator[A]): Rx[A]`
  - `Rx.fromResource[R <: AutoCloseable, A](open: => R)(read: R => Iterator[A]): Rx[A]` closes the resource when the stream completes, fails, is cancelled, or when the subscriber wants no more values (such as a unary call to a streaming method). The close waits for a read in progress.
- **Netty waits like the other two servers.** When the channel's send buffer is full, the thread that emits the value waits until there is room or the channel closes. Each Netty stream already has its own thread for this.
  - An event-loop thread never waits, because that could stall other connections. A value emitted there is queued, as today.
- **A disconnect, a cancel, or `stop()` ends a synchronous source** on all three servers, before its next element.
- **This covers all SSE responses,** not only RPC, since they share the write path.
- **What the docs will say about the limits:**
  - For live data, such as following a log's tail, use `RxBoundedQueue` with `offer`. `RxVar`, timers, and `Rx.queue` accept values faster than the client reads them.
  - `parFlatMap` queues its input without a limit while its slots are busy, until PR 3.
  - The JVM built-in and Native servers close a connection whose client reads nothing for 30 seconds by default (`writeTimeoutMillis`), so a paused follower must reconnect or raise the limit. Netty has no such timeout by default.
- **Tests, on each of the three servers:** a client stops reading a large stream, the producer stops after a bounded number of values, and the client then gets every value in order once it reads again. A disconnect and `stop()` each end an endless iterator and close its resource.

### PR 2: binary frames (own design note)

- A stream response of length-prefixed MessagePack frames, where `Array[Byte]` is raw binary. It has an explicit end frame, so a cut connection is never taken for the end of the stream.
- The client offers the new format after `text/event-stream` in `Accept`. An older server then still answers with SSE, and older clients are unaffected.

### PR 3: Scala.js and asynchronous consumers (own design note)

- The Node.js server and the fetch client can't block, so Rx sources need a way to pause and resume. `parFlatMap` needs the same to stop reading its input while its slots are busy.
- This changes the Rx core. A paused inner stream must not be cancelled by the next outer value of `flatMap`, or data is lost, so it needs its own design and Lean checks.
- Until then, the Node.js server still buffers without a limit. PR 1 documents this.

### Out of scope

- Client-to-server streams (`RxStream` arguments), Electron IPC, and automatic resume.

## Alternatives and Why Not?

- **Pause and resume Rx sources on every server, in PR 1.** It would cover Node.js at once, but it puts the riskiest change (PR 3) before a fix that the JVM and Native can have now.
- **Close an iterator that happens to be `AutoCloseable`.** `iterator.map(f)` returns a plain iterator, so the file would silently stay open.
- **Binary frames first.** Larger chunks on an unbounded send path make the memory problem worse.
- **Credit messages from the client, as in gRPC or Reactive Streams.** TCP flow control already does this for one stream per connection. Credits matter only when streams share a connection.
- **WebSocket for streaming RPC.** It gives binary frames, but needs its own flow control, and the RPC filters, authentication, and status codes for HTTP would need a second path.
- **Only document `RxBoundedQueue`.** It doesn't help on Netty today, because the server drains the queue into its own unbounded buffer.
