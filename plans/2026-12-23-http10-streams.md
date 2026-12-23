# Stream to HTTP/1.0 clients without chunked encoding

## Goals

- An HTTP/1.0 client, such as an older proxy, can read a streamed response: server-sent events or a byte stream.

## Background

- HTTP/1.0 has no chunked encoding, so such a client reads the chunk sizes as part of the body.
- RFC 9112 says a server must not send `Transfer-Encoding` to an HTTP/1.0 client. The body then ends when the server closes the connection.

## Design

- Lane: Standard, pre-approved.
- For an HTTP/1.0 request, the servers send a streamed body as it is, with `Connection: close`, and close the connection at the end.
- This holds even when the client asks for keep-alive, because only the close marks the end of the body.
- All servers do the same: the socket server on the JVM and Native, Netty, and Node.js.
- Responses to HTTP/1.1 clients don't change.

## Alternatives and Why Not?

- Buffer the body and send a `Content-Length`: an event stream may never end.
- Answer 505: these clients can read the stream once it isn't chunked.
