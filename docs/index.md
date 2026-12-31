---
layout: home
markdownStyles: false
title: Uni - One Scala 3 Library for the Whole Stack
description: "Uni is the Scala 3 successor of Airframe: object wiring, logging, JSON/MessagePack, Rx, HTTP, RPC, MCP servers, Parquet and Iceberg on object storage, and testing with minimal dependencies, on JVM, Scala.js, and Scala Native."
---

<llm-exclude>
<!-- The visible page is the UniHome component (docs/.vitepress/theme/UniHome.vue). The llm-only
Markdown below is published only in /uni/index.md and llms-full.txt, as the page's answer-first
summary for AI agents; docSnippets compiles its Scala fences. Keep the two in sync. -->
<UniHome />
</llm-exclude>

<llm-only>

# Uni

**Uni is a Scala 3 library that gives you object wiring (Design), logging,
JSON/MessagePack, Rx, HTTP client/server, RPC, MCP servers, Parquet and Iceberg
tables on object storage, typed LLM APIs, web UI, and testing from one project,
with minimal dependencies, and the same code runs on JVM, Scala.js, and Scala
Native.** It is the Scala 3 successor of [Airframe](https://github.com/wvlet/airframe),
for people who build services, CLIs, and tools in Scala 3 and want one
consistent set of conventions across these concerns.

## Install

::: code-group

```scala [sbt] sbt
// Every Uni release is published to the wvlet Maven repository
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"

libraryDependencies += "org.wvlet.uni" %% "uni" % "__UNI_VERSION__"

// Testing
libraryDependencies += "org.wvlet.uni" %% "uni-test" % "__UNI_VERSION__" % Test
testFrameworks += new TestFramework("wvlet.uni.test.Framework")

// Optional: serve Http.server on Netty (JVM only)
libraryDependencies += "org.wvlet.uni" %% "uni-netty" % "__UNI_VERSION__"
```

```scala [Scala CLI] skip
//> using repository https://repo.wvlet.org/maven2
//> using dep org.wvlet.uni::uni:__UNI_VERSION__
```

:::

## Example: your Scala trait is the API

Scala's types are the schema. From them, Uni derives HTTP endpoints, JSON codecs, a
type-checked client, and tools for AI agents.

Define a service as a Scala trait, in code shared by the server and its clients.
`derives Weaver` gives `Order` its JSON codec:

```scala
package shop

import wvlet.uni.weaver.Weaver

enum Status:
  case Preparing, OutForDelivery, Delivered

case class Order(id: String, status: Status) derives Weaver

trait OrderService:
  def track(id: String): Order
```

`RPCRouter` serves every method of the trait, on the JVM, Node.js, and Scala Native:

```scala
import shop.*
import wvlet.uni.http.Http
import wvlet.uni.http.rpc.RPCRouter

class OrderServiceImpl extends OrderService:
  def track(id: String): Order = Order(id, Status.OutForDelivery)

@main def server =
  val router = RPCRouter.of[OrderService](OrderServiceImpl())
  Http.server
    .withPort(8080)
    .withRPCHandler(router)
    .start(_.awaitTermination())
```

```text
$ curl localhost:8080/shop.OrderService/track -d '{"request":{"id":"A-1024"}}'
{"id":"A-1024","status":"OutForDelivery"}
```

The [sbt-uni plugin](/build/sbt-uni) generates a type-safe client from the same trait, with
`uniHttpClients := Seq("shop.OrderService:rpc")`:

```scala
import shop.client.OrderServiceClient
import wvlet.uni.http.Http

val http = Http.client
  .withBaseUri("http://localhost:8080")
  .newSyncClient
val orders = OrderServiceClient.SyncClient(http)

orders.track("A-1024") // Order("A-1024", Status.OutForDelivery)
```

The same trait is also an [MCP server](/mcp/), whose methods AI agents call as tools:

```scala
import wvlet.uni.ai.mcp.MCP

@main def mcpServer(): Unit =
  val router = RPCRouter.of[OrderService](OrderServiceImpl())
  MCP.server
    .withName("shop")
    .withVersion("0.1.0")
    .withRouter(router)
    .serveStdio()
```

See [RPC](/http/rpc) for async clients, errors, and streaming.

## Why one library?

- **Minimal dependencies.** On the JVM, `uni` depends only on the Scala 3
  standard library. Scala.js and Scala Native add only the platform shims they
  need, such as `java.time` support.
- **One version to upgrade.** Object wiring, logging, codecs, HTTP, and tests are
  released together, so they never disagree on transitive dependencies.
- **One codebase on three platforms.** The same code runs on the JVM, in Node.js or
  the browser, and as a Scala Native binary.

Focused libraries and ecosystems such as sttp, circe, ZIO, and MacWire are good
choices, and if they already serve you well there is no need to switch. Uni
fits best when you want these pieces from one place, especially when targeting
Scala.js or Scala Native.

## What's inside

These come with the one `uni` dependency, except Testing and Build Tools, which are added
on their own. [All Modules](/modules) lists every page.

- **Core:** [Design](/core/design) (object wiring), [logging](/core/logging),
  [Surface](/core/surface), [Result](/core/result), [SettingStore](/core/settings),
  and [utilities](/core/utilities)
- **Data & Files:** [Weaver](/core/weaver) (JSON and MessagePack codecs),
  [JSON](/core/json), [MessagePack](/core/msgpack), [YAML](/text/yaml),
  [Markdown](/text/markdown), [CSV](/text/csv), [Cron](/text/cron), [IO](/core/io),
  [FileSystem](/core/filesystem), [Compression](/core/compression), and [Canvas](/core/canvas) (off-heap memory)
- **Rx & Control Flow:** [Rx](/rx/) ([operators](/rx/operators), [events](/rx/events),
  [concurrency](/rx/concurrency)), [fibers](/control/fiber), [retry](/control/retry),
  [circuit breaker](/control/circuit-breaker), [rate limiter](/control/rate-limiter),
  [cache](/control/cache), [resources](/control/resource), and
  [background tasks](/control/background-task)
- **HTTP & RPC:** [client](/http/client) with [retry](/http/retry),
  [server](/http/server), [router](/http/router), [RPC](/http/rpc) with
  [client generation](/http/rpc#generating-a-client), [authentication](/http/auth),
  [OpenAPI](/http/openapi), [Server-Sent Events](/http/sse),
  [WebSocket](/http/websocket), and [telemetry](/http/telemetry)
- **Cloud Data:** [object storage](/cloud/storage) (S3, GCS, Azure Blob),
  [Parquet](/cloud/parquet), [Iceberg](/cloud/iceberg),
  [Iceberg REST catalogs](/cloud/iceberg-rest), [Unity Catalog](/cloud/unity-catalog),
  [Delta Lake](/cloud/delta), [Arrow IPC](/cloud/arrow), and [MPC1](/cloud/plazma)
- **AI:** typed [LLM APIs](/ai/) (Anthropic, OpenAI, Gemini),
  [MCP servers](/mcp/), and [UiAgent](/dom/agents)
- **Web UI & CLI:** [uni-dom](/dom/rxelement) and [uni-ui](/dom/ui) (Scala.js), the
  [UI gallery](https://wvlet.org/uni/gallery/), [theming](/dom/theming),
  [Electron apps](/http/electron), and [CLI tools](/cli/): [colors](/cli/tint),
  [progress bars](/cli/progress), [line editing](/cli/line-reader), and the
  [command launcher](/cli/launcher)
- **Testing:** [UniTest](/unitest/) (in `uni-test`):
  [assertions](/unitest/assertions), [organizing](/unitest/organizing),
  [fixtures](/unitest/fixtures), [async](/unitest/async), [error paths](/unitest/logs),
  [results](/unitest/results), [property-based testing](/unitest/property),
  [fuzzing](/unitest/fuzzing), [DOM testing](/dom/testing), and
  [running tests](/unitest/running)
- **Build Tools:** [sbt-uni](/build/sbt-uni) (app restart on code changes), [sbt-uni-playwright](/build/sbt-uni-playwright),
  [sbt-uni-crossproject](/build/sbt-uni-crossproject), and
  [sbt-uni-javadoc](/build/sbt-uni-javadoc)

## Web UI

Uni builds browser and desktop UIs in Scala.js. [uni-dom](/dom/rxelement)
(in `uni`) renders plain Scala classes with a type-checked HTML DSL, and an `Rx`
value in the markup re-renders only its part of the DOM. [uni-ui](/dom/ui) adds
ready-made, accessible components styled by one CSS file. The same code runs in
an [Electron](/http/electron) app, and [UiAgent](/dom/agents) lets an AI agent
operate the screen. The [UI gallery](https://wvlet.org/uni/gallery/) runs every
component live next to its code.

## UniTest

[UniTest](/unitest/) is a testing framework for Scala 3. One dependency in the `Test`
scope covers [assertions](/unitest/assertions), [fixtures](/unitest/fixtures) that are
built with object wiring and close `AutoCloseable` resources,
[`Rx` and `Future` tests](/unitest/async), [property-based testing](/unitest/property),
and [fuzzing](/unitest/fuzzing). Your main code does not need Uni, and the same tests
run on the JVM, Scala.js, and Scala Native. The [Quick Start](/unitest/) covers it in
one page.

## Artifacts

| Artifact | Contents | Platforms |
|----------|----------|-----------|
| [`uni`](/guide/installation) | Everything above except testing and build tools; the [uni-ui components](/dom/ui) are in its Scala.js artifact | JVM, Scala.js, Scala Native |
| [`uni-test`](/unitest/) | UniTest framework | JVM, Scala.js, Scala Native |
| [`uni-netty`](/http/server#tuning-one-backend) | Optional Netty backend for `Http.server`, with Netty tuning options | JVM |

## Used by Wvlet

[Wvlet](https://github.com/wvlet/wvlet), a flow-style query language and its
CLI and server, is built on `uni`, `uni-test`, and `uni-netty`.

## For AI agents

- [`llms.txt`](https://wvlet.org/uni/llms.txt) (page index) and
  [`llms-full.txt`](https://wvlet.org/uni/llms-full.txt) (all docs in one file)
- [Uni for AI Agents](/guide/for-ai-agents): canonical imports, an Airframe
  migration table, and common mistakes
- [Context7](https://context7.com/wvlet/uni)
- Claude Code plugin: `/plugin marketplace add wvlet/uni`, then
  `/plugin install uni@uni`

</llm-only>
