# Introduction

**Uni is one Scala 3 library for the whole stack.**

Object wiring, logging, JSON and MessagePack, reactive streams, HTTP clients
and servers, RPC, Parquet and Iceberg on object storage, typed LLM APIs, MCP
servers, a browser UI toolkit, and testing: small, composable pieces that work
the same on the **JVM**, in the **browser and Node.js** (Scala.js), and as
**native binaries** (Scala Native), with minimal dependencies.

It collects the most-used building blocks of the
[Airframe](https://github.com/wvlet/airframe) ecosystem into one Scala 3 library.

::: tip Get started
Add one dependency ([Installation](./installation)) and you have all of it,
with no modules to assemble. For tests, add [`uni-test`](/unitest/).
:::

## Uni in slides

A tour for engineers: RPC and HTTP, cloud data, reactive streams, UI, testing down to Lean
proofs, and APIs for AI agents. Use the arrows to page through, or
[open them on their own page](/slides/uni-for-engineers.html){target="_self"}.

<iframe src="/uni/slides/uni-for-engineers.html?embed=1" title="Uni: One Scala 3 library for the whole stack" style="width: 100%; aspect-ratio: 16 / 9; border: 1px solid var(--vp-c-divider); border-radius: 12px;" loading="lazy" allow="fullscreen" allowfullscreen></iframe>

## A quick taste

A Scala trait is the API. `derives Weaver` gives `Order` its JSON codec, `LogSupport`
logs with the source location, `Design` builds the service, and `RPCRouter` serves every
method of the trait on the JVM, Node.js, or Scala Native:

```scala
import wvlet.uni.design.Design
import wvlet.uni.http.Http
import wvlet.uni.http.rpc.RPCRouter
import wvlet.uni.log.LogSupport
import wvlet.uni.weaver.Weaver

enum Status:
  case Preparing, OutForDelivery, Delivered

case class Order(id: String, status: Status) derives Weaver

trait OrderService:
  def track(id: String): Order

class OrderServiceImpl extends OrderService with LogSupport:
  def track(id: String): Order =
    info(s"Tracking ${id}")        // logs with source file + line
    Order(id, Status.OutForDelivery)

@main def server =
  Design.newDesign
    .bindImpl[OrderService, OrderServiceImpl]
    .build[OrderService] { service =>   // wired, started, and cleaned up
      Http.server
        .withPort(8080)
        .withRPCHandler(RPCRouter.of[OrderService](service))
        .start(_.awaitTermination())
    }
```

```text
$ curl localhost:8080/OrderService/track -d '{"request":{"id":"A-1024"}}'
{"id":"A-1024","status":"OutForDelivery"}
```

Next, [generate a type-safe client](/http/rpc#generating-a-client) from the trait, or serve it
to AI agents as an [MCP server](/mcp/).

## Why Uni?

- **Minimal dependencies.** On the JVM, `uni` depends only on the Scala 3
  standard library.
- **One codebase, three runtimes.** The same source compiles for the JVM,
  Scala.js, and Scala Native.
- **Composable.** Small, focused APIs that combine with each other.
- **Scala 3 first.** Built around `derives`, `given`, enums, and macros.
- **Production-tested.** Refined from the Airframe ecosystem, and used by
  [Wvlet](https://github.com/wvlet/wvlet).

## Uni and Airframe

Uni is the Scala 3 successor of [Airframe](https://github.com/wvlet/airframe).
The two projects have different goals:

- **Uni** supports only Scala 3, so its APIs use Scala 3 features throughout.
  It bundles the core
  utilities into a few modules (`uni`, `uni-netty`, `uni-test`) instead of
  many `airframe-*` artifacts.
- **Airframe** supports both Scala 2 and Scala 3, and it remains maintained.
  There is no plan to deprecate it.

::: tip Which one should I use?
For a new Scala 3 project, use Uni. If your project still needs Scala 2, or you
depend on Airframe modules that Uni doesn't cover, keep using Airframe. See the
[Airframe migration table](./for-ai-agents#how-do-i-migrate-from-airframe) for
how APIs map between them.
:::

## What's inside

These come with the one `uni` dependency, except Testing and Build Tools, which are added on their
own. The groups match the cards on the [home page](/). [All Modules](/modules) lists every page.

#### Core

| Module | Description |
|--------|-------------|
| [Design](/core/design) | Object wiring with lifecycle management |
| [Logging](/core/logging) | Logging with source-location tracking |
| [Surface](/core/surface), [Result](/core/result), [SettingStore](/core/settings), [Utilities](/core/utilities) | Type introspection, typed errors, persisted settings, IDs and encodings |

#### Data & Files

| Module | Description |
|--------|-------------|
| [Weaver](/core/weaver) | JSON, MessagePack, and `Map` codecs from one `derives Weaver` |
| [JSON](/core/json) and [MessagePack](/core/msgpack) | Pure-Scala parsers, value trees, and a JSON query DSL |
| [YAML](/text/yaml), [Markdown](/text/markdown), [CSV](/text/csv), and [Cron](/text/cron) | Text formats, with Weaver decoding for YAML and CSV |
| [IO](/core/io) and [FileSystem](/core/filesystem) | Cross-platform file I/O with `IOPath`, and subprocesses |
| [Compression](/core/compression) | Zstandard and gzip for bytes and files |
| [Canvas](/core/canvas) | Off-heap memory buffers larger than 2 GB |

#### Rx & Control Flow

| Module | Description |
|--------|-------------|
| [Rx](/rx/) | Reactive streams and variables for async code and UI state: [events](/rx/events), [operators](/rx/operators), and [concurrency](/rx/concurrency) |
| [Control](/control/) | [Retry](/control/retry), [circuit breaker](/control/circuit-breaker), [rate limiter](/control/rate-limiter), [cache](/control/cache), [resources](/control/resource), [background tasks](/control/background-task), and [fibers](/control/fiber) |

#### HTTP & RPC

| Module | Description |
|--------|-------------|
| [HTTP Client](/http/client) | Sync and async clients with automatic [retry](/http/retry) and streaming |
| [REST Server](/http/server) | A built-in server on every platform (or Netty on the JVM), with an annotation [router](/http/router) |
| [RPC](/http/rpc) | Scala traits as remote services, with [type-safe clients generated](/http/rpc#generating-a-client) at build time |
| [Authentication](/http/auth) | Protect a server with tokens from your identity provider, and log users in from CLIs and browsers |
| [OpenAPI](/http/openapi) | OpenAPI 3.0 documents from `@Endpoint` routes |
| [Telemetry](/http/telemetry) | Traces and metrics for Datadog or any OpenTelemetry backend |
| [Server-Sent Events](/http/sse) and [WebSocket](/http/websocket) | Server-to-client streaming and bidirectional connections |

#### Cloud Data

| Module | Description |
|--------|-------------|
| [Object Storage](/cloud/storage) | S3, R2, MinIO, Google Cloud Storage, and Azure Blob without the cloud SDKs |
| [Parquet](/cloud/parquet) | Read and write Parquet files and partitioned datasets |
| [Iceberg](/cloud/iceberg) and [Delta Lake](/cloud/delta) | Read, write, update, and compact Iceberg tables. Read, append to, and overwrite Delta Lake tables |
| [Iceberg REST](/cloud/iceberg-rest) and [Unity Catalog](/cloud/unity-catalog) | Read and write the tables of a catalog, shared with other engines |
| [MPC1](/cloud/plazma) | Read and write the column-oriented files of PlazmaDB |
| [Arrow IPC](/cloud/arrow) | Exchange column batches with pyarrow, polars, and Arrow JS |

#### AI

| Module | Description |
|--------|-------------|
| [LLM APIs](/ai/) | Typed Anthropic, OpenAI, and Gemini (also on Vertex AI and Bedrock) APIs, with converters between vendors |
| [MCP Servers](/mcp/) | A Scala trait as an MCP server whose methods AI agents call as tools |
| [UiAgent](/dom/agents) | Let an AI agent read and operate a uni-ui screen |

#### Web UI & CLI

| Module | Description |
|--------|-------------|
| [Web UI](/dom/) | Reactive browser UIs (Scala.js): RxElement and the HTML DSL in `uni`, ready-made [uni-ui](/dom/ui) components, and [theming](/dom/theming) |
| [Desktop Apps](/http/electron) | Electron apps with a Scala.js renderer and typed RPC to the main process |
| [CLI](/cli/) | [Terminal styling](/cli/tint), [progress bars](/cli/progress), [line editing](/cli/line-reader), and [command launching](/cli/launcher) |

#### Testing

| Module | Description |
|--------|-------------|
| [UniTest](/unitest/) | Cross-platform test framework (`uni-test`): [assertions](/unitest/assertions), [organizing](/unitest/organizing), [fixtures](/unitest/fixtures), [async](/unitest/async), [error paths](/unitest/logs), [results](/unitest/results), [property-based testing](/unitest/property), [fuzzing](/unitest/fuzzing), [DOM testing](/dom/testing), and [running tests](/unitest/running) |

#### Build Tools

| Module | Description |
|--------|-------------|
| [sbt plugins](/build/sbt-uni) | App restart on code changes, [browser tests](/build/sbt-uni-playwright), [cross-building](/build/sbt-uni-crossproject), and [small javadoc jars](/build/sbt-uni-javadoc) |

## Next steps

- [**Installation**](./installation): add Uni to your sbt or Scala CLI project
- [**Design Principles**](./principles): the architecture and the *why*
- [**All Modules**](/modules): every module page, grouped by task
