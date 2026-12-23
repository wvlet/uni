# Find disconnected clients of idle streams sooner

## Goals

- When the client of an idle response stream leaves, the built-in JVM and Native server stops the stream within about a second, and frees its thread and streaming slot.

## Background

- The worker thread of a stream waits for the stream to end. An idle stream writes nothing, so only a check of the socket shows that the client left.
- That check ran every `idleTimeoutMillis`, 30 seconds by default.

## Design

- Lane: Express. A fix with a clear cause.
- Check once per second, or per `idleTimeoutMillis` if that is shorter. A check is one read that doesn't wait, so an idle stream costs one system call per second.
- As before, a client that closes only its sending side counts as gone, as it does on Netty. The server now notices this after a second as well.
- The probe discards what the client sends during a stream. Those bytes may be the start of a pipelined request, so the server closes the connection after such a stream.

## Alternatives and Why Not?

- Wait in `poll` for the socket and the end of the stream together: it needs a second descriptor per stream to wake the worker, for little gain over a one-second check.
