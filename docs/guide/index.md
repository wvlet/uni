# Introduction

**Uni is one Scala 3 library for the whole stack.**

Object wiring, logging, JSON and MessagePack, reactive streams, HTTP clients
and servers, RPC, Parquet and Iceberg on object storage, typed LLM APIs, MCP
servers, a browser UI toolkit, and testing: small, composable pieces that work
the same on the **JVM**, in the **browser and Node.js** (Scala.js), and as
**native binaries** (Scala Native), with minimal dependencies.

It distills the most-used building blocks of the
[Airframe](https://github.com/wvlet/airframe) ecosystem into one cohesive,
Scala-3-first library.

::: tip Get going in 30 seconds
Add one dependency ([Installation](./installation)) and you have all of it,
with no modules to assemble.
:::

## A quick taste

A JSON endpoint in a handful of lines: `Design` builds `GreetingApi` and its
`Greeter` through their constructors, `LogSupport` logs with the source
location, `derives Weaver` gives `Greeting` its JSON codec, and `Http.server`
serves the `@Endpoint` methods on the JVM (JDK 24+), Node.js, or Scala Native:

```scala
import wvlet.uni.design.Design
import wvlet.uni.http.{Http, HttpMethod}
import wvlet.uni.http.router.{Endpoint, Router, RouterHandler}
import wvlet.uni.log.LogSupport
import wvlet.uni.weaver.Weaver

case class Greeting(name: String, message: String) derives Weaver

class Greeter:
  def greet(name: String): Greeting =
    Greeting(name, s"Hello, ${name}!")

class GreetingApi(greeter: Greeter) extends LogSupport:
  @Endpoint(HttpMethod.GET, "/hello/:name")
  def hello(name: String): Greeting =
    info(s"Greeting ${name}")      // logs with source file + line
    greeter.greet(name)

@main def server =
  Design.newDesign.build[GreetingApi] { api =>   // wired, started, and cleaned up
    val router = Router.of[GreetingApi]
    Http.server
      .withPort(8080)
      .withRxHandler(RouterHandler.withControllers(router, api))
      .start(_.awaitTermination())
  }
```

```text
$ curl localhost:8080/hello/Uni
{"name":"Uni","message":"Hello, Uni!"}
```

## Why Uni?

- **Minimal dependencies.** On the JVM, `uni` depends only on the Scala 3
  standard library.
- **One codebase, three runtimes.** The same source compiles for the JVM,
  Scala.js, and Scala Native.
- **Composable.** Small, focused APIs designed to combine, not to lock you in.
- **Scala 3 first.** Built around `derives`, `given`, enums, and macros.
- **Production-tested.** Refined from the Airframe ecosystem, and used by
  [Wvlet](https://github.com/wvlet/wvlet).

## Uni and Airframe

Uni is the Scala 3 successor of [Airframe](https://github.com/wvlet/airframe).
The two projects have different goals:

- **Uni** supports only Scala 3. Dropping Scala 2 lets it make full use of
  Scala 3 features in its APIs and implementation. It also bundles the core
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
own. The groups match the cards on the [home page](/); [All Modules](/modules) lists every page.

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
| [OpenAPI](/http/openapi) | OpenAPI 3.0 documents from `@Endpoint` routes |
| [Telemetry](/http/telemetry) | Traces and metrics for Datadog or any OpenTelemetry backend |
| [Server-Sent Events](/http/sse) and [WebSocket](/http/websocket) | Server→client streaming and bidirectional connections |

#### Cloud Data

| Module | Description |
|--------|-------------|
| [Object Storage](/cloud/storage) | S3, R2, MinIO, Google Cloud Storage, and Azure Blob without the cloud SDKs |
| [Parquet](/cloud/parquet) | Read and write Parquet files and partitioned datasets |
| [Iceberg](/cloud/iceberg) and [Delta Lake](/cloud/delta) | Read, write, update, and compact Iceberg tables; read Delta Lake tables |
| [MPC1](/cloud/plazma) | Read and write the column-oriented files of PlazmaDB |
| [Arrow IPC](/cloud/arrow) | Send column batches to pyarrow, polars, and Arrow JS |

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
