# Time Netty response writes by progress

## Goals

- A client that keeps reading gets the whole of a large body, however slowly it reads.
- A client that stops reading still loses its connection after the write timeout.

## Background

- Netty's `WriteTimeoutHandler` limits the total time of each write. An in-memory body is one write, so a slow client can hit the limit while it still reads.
- The built-in JVM and Native server already times progress.

## Design

- Lane: Express. A fix with a clear cause.
- Replace the handler with one that closes the connection only when no bytes leave its send queue for the timeout.
- The timeout stays off by default on Netty.

## Alternatives and Why Not?

- Split large bodies into small writes: it times each piece rather than progress, and adds work to every response.
