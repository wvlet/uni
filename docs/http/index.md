# HTTP & RPC

The `uni` module has an HTTP client, an HTTP server, and typed RPC for the JVM,
Scala.js, and Scala Native. The client runs on the JVM
(`java.net.http`), Scala.js (Fetch and Node.js), and Scala Native (libcurl). The
server is built into `uni` on the JVM (JDK 24+) and Scala Native, uses Node.js
`http` on Scala.js, and can run on Netty on the JVM with the optional `uni-netty`
module.

## Overview

| Component | Description |
|-----------|-------------|
| [HTTP client](./client) | Sync and async HTTP clients |
| [REST server](./server) | Cross-platform HTTP server (built-in, Netty, or Node.js) with routing |
| [Router](./router) | Type-safe route definitions |
| [RPC](./rpc) | Type-safe remote calls over HTTP, with client code generation |
| [Server-Sent Events](./sse) | One-way streaming from server to client |
| [Authentication](./auth) | Verify JWTs from identity providers |
| [WebSocket client](./websocket) | Cross-platform bidirectional WebSocket client |
| [OpenAPI](./openapi) | OpenAPI 3.0 documents from `@Endpoint` routes |
| [HTTP retry](./retry) | Automatic retry for transient failures |
| [MCP Server (stdio)](../mcp/) | A Scala trait as an MCP server that AI agents call as tools |
| [Desktop apps (Electron)](./electron) | Typed RPC between an Electron main process and a Scala.js renderer |

## Quick start

```scala
import wvlet.uni.http.{Http, Request}

// Create a client
val client = Http.client.newSyncClient

// Make a GET request
val response = client.send(Request.get("https://api.example.com/users"))
println(response.contentAsString)

// Close the client
client.close()
```

## Async client with Rx

```scala
import wvlet.uni.http.Http

val asyncClient = Http.client.newAsyncClient

asyncClient
  .send(Request.get("https://api.example.com/data"))
  .map(_.contentAsString)
  .subscribe { content =>
    println(s"Received: ${content}")
  }
```

## Package

```scala
import wvlet.uni.http.*
```
