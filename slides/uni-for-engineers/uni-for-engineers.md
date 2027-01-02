---
deck: true
title: "Uni: One Scala 3 library for the whole stack"
description: "A tour of Uni for engineers: one Scala 3 library for RPC and HTTP, cloud data, reactive streams, UI, tests down to Lean proofs, and AI agents."
author: Taro L. Saito
date: 2026-12-30
theme: uni
mode: light
footer: "Uni · wvlet.org/uni"
section_slides: false
tags: [uni, scala, engineering]
---
--- title

# Uni: One Scala 3\
library for\
*the whole stack*

A tour for engineers: runtimes, speed, testing, and APIs for AI agents{.subtitle}

**Taro L. Saito**{.meta}

December 30, 2026{.meta}

=== notes
The story in one line: write ordinary Scala 3 once with one library, run it on the JVM, in the browser, or as a native binary, keep it correct with layered tests down to Lean proofs, and let AI agents read, write, and call it.

--- section

# One *library*

--- columns 3:2

# Many libraries, or *one* Uni?

![Many libraries, or one Uni? A developer and an AI assistant assemble a tangled tower of libraries, while a unicorn carries all of them in one bag](images/many-libraries-or-one-uni.webp){h=420 round shadow}

Image from the [Introducing Uni](https://wvlet.org/uni/blog/introducing-uni) blog post {.small .muted}

=== col

- **One dependency**, one version to upgrade
- **One convention** across every module
- **One set of docs** for people and agents
- **One codebase** for JVM, browser, and native

Assemble it yourself, or **learn one library and build the whole app**.{.takeaway}

=== notes
From the "Introducing Uni" blog post. Left: assemble it yourself, from a tangled tower of HTTP, JSON, logging, RPC, object wiring, MCP, CLI, and testing libraries, each with its own docs, versions, and platform support. Right: Uni carries them in one bag. The banner: love the ecosystem? Mix and match; Uni plays well with others.

---

# What comes with one dependency

- :plug: **Wiring and logging** `Design` and `LogSupport`
- :braces: **Data formats** JSON, MessagePack, YAML, CSV, Markdown
- :radio-tower: **HTTP and RPC** Clients, servers, streaming, login
- :activity: **Rx** Streams and reactive state
- :cloud: **Cloud data** Parquet, Iceberg, Delta, Arrow
- :bot: **AI** LLM APIs and MCP servers
- :layout-dashboard: **UI** Web components and Electron apps
- :flask-conical: **Testing** Unit, property, fuzz, and UI tests
{.grid}

--- columns 1:1

# No third-party dependencies to align, exclude, or shade

On the JVM, `uni` depends only on the Scala standard library.{.subtitle}

### :git-fork: The usual JVM stack
- **Jackson**, **Hadoop** for Parquet
- **Cloud SDKs** for object storage
- **JNI codecs** for compression
- Each brings its own dependency tree, and most run **only on the JVM**

=== col

### :feather: Uni
- **Pure Scala**, from codecs to cloud clients
- **No version conflicts** with your other libraries
- **Native codecs** only if you opt in
- **Same code** on every platform

=== row

No version conflicts, and the same modules **run in the browser**.{.takeaway}

=== notes
From the minimal-dependencies ADR (2026-12-01). `uni-test` adds only the test-runner interfaces; on Scala.js and Native Uni adds only platform shims (java.time, SecureRandom, DOM) and, on Native, the system's libcurl and zlib. Netty is isolated in the optional `uni-netty` module. The trade-off: Uni maintains its own codecs and clients and cross-checks them against DuckDB, pyarrow, and snappy-java. Keep the tone respectful: Jackson and Hadoop are great libraries; the point is what their transitive trees cost a library that targets three platforms.

--- section {show}

# JVM, browser, and *native*

--- columns 3:2

# Choose the runtime at deploy time, not in the code

```mermaid
flowchart LR
  src[Your Scala code with Uni]:::accent --> jvm[JVM bytecode]
  src --> js[JavaScript]
  src --> bin[Native binary]:::dark
  jvm --> r1[Peak throughput]
  js --> r2[Node.js and browsers]
  bin --> r3[Small, no JVM to install]:::dark
```

=== col

- **One source tree** compiles for the JVM, Scala.js, and Scala Native
- **Same calls**: `Http.server` picks each platform's server
- **Dead code removed**: the linker drops what you don't call
- **Ordinary Scala**: no ownership or lifetimes

=== notes
Uni ships its own sbt-uni-crossproject plugin; platform-specific code lives in `.jvm`, `.js`, `.native` folders, and shared code is the default.

--- columns 3:2

# Pure Scala lets a browser tab read a data lake

```scala js reset
// In the browser: no Hadoop, no SDK
val rows: Rx[Seq[Event]] = Parquet
  .openUrlAsync("https://example.com/data/events.parquet")
  .flatMap(_.readAllAsync[Event]())

// A file the user dropped onto the page
val dropped: Rx[Seq[Event]] = Parquet
  .openAsync(BlobSource(file, file.name))
  .flatMap(_.readAllAsync[Event]())
```

=== col

- **Range reads**: only the needed bytes cross the network
- **In the browser**: Parquet, Iceberg, Delta, Arrow
- **From TypeScript**: the npm package `@wvlet/uni`
- **One JVM-only dependency** would rule this out

=== notes
Browser reads need the server to answer Range requests with 206 and allow them through CORS; Uni's StaticFiles does. Iceberg deletes, updates, compaction, and schema changes are not in browsers yet; reads, creates, appends, and overwrites are, for Iceberg and Delta tables alike.

--- columns 1:1

# *Wvlet* builds on Uni to run on every platform

Wvlet is a flow-style query language built on `uni` and `uni-test`.{.lead}

- **Its own engine** on the JVM, Node.js, browsers, or native
- **Or SQL** for DuckDB, Trino, Snowflake, Hive
- **One codebase**: compiler, CLI, server, playground
- **Uni** reads and writes the data files

=== col

```wvlet
from orders
where amount >= 20
group by customer
agg _.count as orders, amount.sum as total
order by total desc
limit 10
```

A complex program, one codebase, four places to run it.{.takeaway}

=== notes
Source for the runtimes list: wvlet.org ("in-process on the JVM, Node.js, browsers, or as a native binary, or compile them to SQL"). The sample query compiles with Wvlet 2026.12.3.

--- section {show}

# RPC and *HTTP*

---

# One trait is an RPC API for Scala, HTTP, and AI agents

### :file-code: 1 · Define the API
```scala reset
enum Status:
  case Preparing, OutForDelivery, Delivered
case class Order(id: String, status: Status)
  derives Weaver
trait OrderService:
  def track(id: String): Order
```

=== col

### :plug: 2 · Expose it
```scala
val router = RPCRouter.of[OrderService](impl)
// RPC over HTTP
Http.server.withRPCHandler(router)
// Tools for AI agents
MCP.server.withRouter(router)
```

=== row

### :code: From Scala
```scala
orders.track("A-1024")
// Order(A-1024, OutForDelivery)
```

=== col

### :globe: Over HTTP
```http
POST /shop.OrderService/track
{"request":{"id":"A-1024"}}
→ {"id":"A-1024", "status":…}
```

=== col

### :bot: From an AI agent
```text
> Where is my order A-1024?
● track(id: "A-1024")
It is out for delivery.
```

=== notes
The same example as the top of wvlet.org/uni. `derives Weaver` gives Order its JSON and MessagePack codecs; `RPCRouter.of[OrderService]` turns each method of the trait into an endpoint. The Scala call uses a generated client (next slide); the HTTP call is a POST whose JSON body names the arguments under "request"; the agent's wording is an example. Services are wired with `Design`, and `LogSupport` adds logging with source locations.

--- columns 1:1

# Generated clients call the server like a local method

```scala sbt
// build.sbt: generate clients from the trait
lazy val app = project
  .enablePlugins(UniPlugin)
  .dependsOn(api)
  .settings(uniHttpClients :=
    Seq("shop.OrderService:both"))
```

```scala reset
val http = Http.client.withBaseUri(serverUrl)

val sync = OrderServiceClient.SyncClient(http.newSyncClient)
sync.track("A-1024")              // Order

val async = OrderServiceClient.AsyncClient(http.newAsyncClient)
async.track("A-1024")             // Rx[Order]
```

=== col

- **Compile-checked**: a rename breaks every stale caller
- **One wire format**: Weaver on both sides
- **Retries and timeouts** built in
- **Same client**, each platform's transport:

| Platform | Transport |
|---|---|
| JVM | `java.net.http` |
| Browser, Node.js | Fetch API |
| Scala Native | libcurl |
{.small}

=== notes
Client generation runs at build time via sbt-uni; the generated client is ordinary code that compiles for any platform the trait supports. Without codegen, `RPCClient.of[T].newSyncClient(http)` and `rpc.call("method", args*)`. In browsers use the async client (no synchronous HTTP there).

--- columns 3:2

# Return an `RxStream` to stream every value to the client

```scala reset
trait ChatApi:
  def streamReply(prompt: String): RxStream[String]

class ChatApiImpl extends ChatApi:
  def streamReply(prompt: String): RxStream[String] =
    RxStream(Rx.fromSeq(Seq("Hello", ", ", prompt)))

// Client: each token arrives as the server emits it
val rpc = RPCClient.of[ChatApi]
  .newAsyncClient(Http.client.newAsyncClient)
rpc.stream[String]("streamReply", "Uni")
  .run(token => print(token))
```

=== col

- **Server-Sent Events**: one event per value
- **Cancel to stop**: `take(n)` also stops the server
- **Typed errors** mid-stream
- **Every transport**, including Electron IPC

=== notes
Model tokens, progress updates, and log lines are the typical use. A plain `call` to the same method returns just the first value. Started streams are not retried, since they can't be replayed.

--- columns 1:1

# `@Endpoint` routes give you REST URLs and OpenAPI

```scala reset
class UserApi:
  @Endpoint(HttpMethod.GET, "/v1/users/:id")
  def getUser(id: String): User = ???

  @Endpoint(HttpMethod.POST, "/v1/users")
  def createUser(req: CreateUserRequest): User = ???

Http.server
  .withPort(8080)
  .withRxHandler(RouterHandler(Router.of[UserApi]))
  .start(_.awaitTermination())
```

=== col

- **Routes from annotations**, built at compile time
- **Case classes** in and out
- **OpenAPI** generated from the routes
- **RPC** for your clients, **REST** for public URLs

=== notes
Combine controllers with Router.of[A].andThen(Router.of[B]). OpenAPI: OpenAPI.of(Router.of[UserApi], config).toYAML.
`Http.server` runs with `uni` alone on the JVM, Node.js, and Scala Native (`uni-netty` is optional). On the JVM, Uni needs JDK 24 or later. OpenAPI generation works on the JVM, Scala.js, and Scala Native; it maps `/v1/users/:id` to `/v1/users/{id}`.

--- columns 1:1

# Uni's RPC server is among the fastest, in a fraction of the memory

```chart {h=300}
{
 "grid": {
  "left": 8,
  "right": 56,
  "top": 10,
  "bottom": 44,
  "containLabel": true
 },
 "xAxis": {
  "type": "value",
  "name": "thousand req/s, higher is better",
  "nameLocation": "middle",
  "nameGap": 28
 },
 "yAxis": {
  "type": "category",
  "data": [
   "Python \u00d716",
   "Ruby \u00d716",
   "Uni Native",
   "Node \u00d716",
   "Rust",
   "Uni JVM"
  ]
 },
 "series": [
  {
   "type": "bar",
   "barWidth": "58%",
   "data": [
    {
     "value": 30,
     "itemStyle": {
      "color": "#c3cbcd",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 45,
     "itemStyle": {
      "color": "#c3cbcd",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 74,
     "itemStyle": {
      "color": "#00b3c8",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 79,
     "itemStyle": {
      "color": "#c3cbcd",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 89,
     "itemStyle": {
      "color": "#c3cbcd",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 94,
     "itemStyle": {
      "color": "#00788a",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    }
   ],
   "label": {
    "show": true,
    "position": "right",
    "fontWeight": 600,
    "color": "var(--deck-fg)",
    "textBorderWidth": 0
   }
  }
 ]
}
```

=== col

```chart {h=300}
{
 "grid": {
  "left": 8,
  "right": 56,
  "top": 10,
  "bottom": 44,
  "containLabel": true
 },
 "xAxis": {
  "type": "value",
  "name": "MB, lower is better",
  "nameLocation": "middle",
  "nameGap": 28
 },
 "yAxis": {
  "type": "category",
  "data": [
   "Node \u00d716",
   "Python \u00d716",
   "Uni JVM",
   "Ruby \u00d716",
   "Uni Native",
   "Rust"
  ]
 },
 "series": [
  {
   "type": "bar",
   "barWidth": "58%",
   "data": [
    {
     "value": 3045,
     "itemStyle": {
      "color": "#c3cbcd",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 940,
     "itemStyle": {
      "color": "#c3cbcd",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 650,
     "itemStyle": {
      "color": "#00788a",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 635,
     "itemStyle": {
      "color": "#c3cbcd",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 27,
     "itemStyle": {
      "color": "#00b3c8",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    },
    {
     "value": 24,
     "itemStyle": {
      "color": "#c3cbcd",
      "borderRadius": [
       0,
       4,
       4,
       0
      ]
     }
    }
   ],
   "label": {
    "show": true,
    "position": "right",
    "fontWeight": 600,
    "color": "var(--deck-fg)",
    "textBorderWidth": 0
   }
  }
 ]
}
```

=== row

On Scala Native, the same code gives up ~20% throughput for a **25× smaller footprint**.{.takeaway}

Same `TodoApi` endpoint, 3.4 KB gzipped response, 16 connections, one machine.{.small .muted}

=== notes
CPU per request: Uni JVM 72 µs, Uni Native 97 µs, Rust (axum on tokio) 58 µs. Pick the JVM for peak throughput (JIT, thread-local allocation); Native for a small binary with no JVM to install.
Uni on the JVM serves the most requests here; the same code built as a native binary needs 27 MB instead of 650 MB. 50 todos, 3.4 KB JSON gzipped, 16 connections. Node, Ruby (Puma), and Python (FastAPI) run as 16 processes, matching Uni's 16 workers; memory is summed over processes. Rust is axum on tokio.

--- columns 3:2

# `AuthFilter` checks login tokens before your code runs

```scala reset
case class User(id: String, email: Option[String])
val Identity = RequestAttribute[User]("identity")

// Finds the provider's signing keys by OpenID Connect discovery
val verifier = Oidc
  .verifier("https://dev-123456.okta.com/oauth2/default")
  .withAudience("api://default")

val auth = AuthFilter(Identity, verifier) { jwt =>
  User(jwt.subject.getOrElse(""), jwt.stringClaim("email"))
}.withPublicPaths("/", "/assets", "/health")

Http.server.withFilter(auth).withRPCHandler(router)
```

=== col

- **Any OpenID provider**: Okta, Auth0, Google, Entra ID, Keycloak
- **Your own user type** in RPC methods, REST controllers, and MCP tools
- **Key rotation** needs no restart
- **Logins** for CLIs and browsers with `OAuthClient`

=== notes
From docs/http/auth.md (package wvlet.uni.auth). Pure Scala, on the JVM, Scala.js, and Scala Native. An RPC method takes a RequestAttributes parameter and reads Identity from it; the server fills it, so a caller can't set it, and generated clients and MCP tool schemas don't show it. A missing or invalid token gets 401; when the provider's keys can't be fetched the answer is 503, so clients keep their tokens. Signatures: RS256 and ES256 for provider keys, HS256 for keys you hold. OAuthClient has the device flow for CLIs, and BrowserLogin runs the authorization code flow with PKCE. Server filters don't run on WebSocket connections, so AuthFilter doesn't protect WebSocket routes.

--- columns 3:2

# Telemetry goes to Datadog or any OpenTelemetry backend

```scala js reset
val telemetry = Telemetry()
  .withServiceName("orders")
  .withOtlp(OtlpConfig().withEndpoint("http://localhost:4318"))

Http.server.withFilter(TelemetryFilter(telemetry)) // RPC, REST
Http.client.withTelemetry(telemetry)               // calls out
MCP.server.withTelemetry(telemetry)                // agent tools
// LLM clients: OpenTelemetry GenAI spans and token metrics

// In the browser: presses, changes, dialogs, tabs
UiTelemetry.install(UiTelemetrySink.relay())
```

=== col

```mermaid {h=230}
flowchart TB
  B[UiTelemetry in the browser] -->|relay| S[Uni server: Telemetry]:::accent
  S -->|OTLP| D[Datadog Agent or OTel Collector]:::dark
  B -.->|custom actions| R[Datadog RUM]
```

- **Every platform**, even where no agent attaches
- **One trace** across services, with or without the Datadog agent
- **Private by default**: no query strings, RPC arguments, or prompts

=== notes
From docs/http/telemetry.md and docs/dom/telemetry.md. The Datadog and OpenTelemetry Java agents still work with no code changes on the JVM, but they can't see RPC method names, the built-in socket server, or Native and Scala.js services; Uni's built-in tracing covers those. RPC spans are named after the method (OrderApi/getOrder), @Endpoint spans after the route template. UiTelemetry names components by stable refs from the same registry UiAgent uses (button:save), records no values by default, redacts secret and password fields, and supports sampling. The browser can't post OTLP to the Datadog Agent, so UiTelemetryRelay on the page's own server forwards UI events to the OTLP /v1/logs endpoint. UiTelemetrySink.datadogRum() reports each event as a RUM custom action instead.

--- section {show}

# Cloud *data*

---

# Read and write a data lake from a service, a CLI, or a browser

- :database: **Object storage** S3, GCS, Azure, R2, MinIO
- :table: **Parquet** Filters skip files and row groups
- :snowflake: **Iceberg** Reads v1–v3, writes v2 and v3
- :clock: **Delta Lake** Read, write, and time travel
- :arrow-left-right: **Arrow IPC** pyarrow, polars, cuDF
- :package: **Few dependencies** No Hadoop or cloud SDKs
{.grid}

=== notes
All in the `uni` artifact under `wvlet.uni.cloud`. Iceberg and Delta reads, creates, appends, and overwrites also run in browsers through the async methods. Delta writes create, append to, and overwrite tables; they write no deletion vectors.

--- columns 3:2

# An Iceberg table in S3, end to end

```scala reset
case class Order(id: Long, customer: String, dt: LocalDate, amount: Double)
    derives Weaver

val root    = "s3://my-bucket/warehouse/orders/"
val asTable = ParquetDatasetWriteOptions.default
  .withTableFormat(ParquetTableFormat.Iceberg)
  .withPartitionBy("dt")
val append  = asTable.withMode(ParquetWriteMode.Append)

Parquet.writeDataset(root, Seq(Order(1, "aina", day, 12.5)), asTable)
Parquet.writeDataset(root, Seq(Order(2, "leo", day, 40.0)), append)

val large = Parquet.dataset(root)
  .readAs[Order](
    ParquetReadOptions.default.withFilter(col("amount") >= 20.0))
```

=== col

- **The case class is the schema**
- **Append** adds a snapshot
- **Filters** prune partitions, files, and row groups
- **Readable** by Spark, Trino, DuckDB

=== notes
Simplified from the Cloud Data page (it closes the dataset with try/finally). `ObjectStore.s3()` finds AWS credentials as the AWS SDK does: env vars, ~/.aws profiles and SSO, and EC2/ECS/EKS metadata. `gs://` and `az://` roots work the same way.

--- columns 3:2

# Write to the tables that a catalog shares with other engines

```scala reset
// Any Iceberg REST catalog, such as Lakekeeper
val catalog = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://catalog.example.com/api/catalog")
    .withWarehouse("analytics")
    .withBearerToken(token)
    .withVendedCredentials
)
val visits = IcebergTableId.of("web", "visits")
catalog.writeDataset(visits, rows, append)
catalog.deleteRows(visits, col("page") === "/blog")

// Unity Catalog, on Databricks or open source
val unity = UnityCatalog(
  UnityCatalogConfig().withUri(uri).withToken(token))
val orders = unity.dataset("main.sales.orders")
```

=== col

| Table | Read {nowrap} | Write {nowrap} |
|---|:-:|:-:|
| **Iceberg REST** | ✓ | ✓ |
| **Databricks**: managed Iceberg | ✓ | ✓ |
| **Unity**: external Delta, Parquet | ✓ | ✓ |
| **Unity**: managed Delta | ✓ | – |
{.small}

- **Short-lived credentials** come from the catalog
- **Concurrent commits** retry on the new snapshot

=== notes
From docs/cloud/iceberg-rest.md and docs/cloud/unity-catalog.md. On the JVM, Scala Native, and Node.js, not in browsers. A bearer token suits Lakekeeper, R2, and Unity Catalog; Polaris takes withOAuth2, and AWS Glue and S3 Tables take withSigV4. Open-source Unity Catalog serves its Iceberg endpoint read-only, so managed Iceberg writes need Databricks. The Iceberg REST client also creates tables, updates rows, changes schemas, compacts, and expires snapshots. Uni retries an Iceberg commit up to four attempts after a conflict; a Delta append that loses the race commits after the winner, and an overwrite fails if another writer changed the files it replaces. Managed Delta tables take writes through catalog-managed commits, which Uni doesn't support.

--- columns 2:3

# On 8 threads, pure-Scala Iceberg writes are faster than DuckDB's

- **1M rows** of TPC-H `lineitem`, already in memory
- **Faster in every case**, with DuckDB on 18 threads
- **Verified** by DuckDB and pyiceberg reads
- **On one thread**, DuckDB is ahead with ZSTD

=== col

```chart {h=400}
type: horizontal-bar
x: [ZSTD partitioned, ZSTD, Snappy partitioned, Snappy]
series:
  Uni JVM, 8 threads (ms): [122, 256, 97, 120]
  DuckDB 2.0.1, 18 threads (ms): [143, 270, 136, 217]
labels: true
x_axis_title: "ms, lower is better"
```

=== notes
From the Uni 2026.3.0 release post. Partitioned by ship mode. Single-threaded: Uni 252/344/452/549 ms vs DuckDB 269/391/313/453 ms. Columns are encoded and compressed in parallel. These numbers predate the faster ZSTD compressor of #1582. Benchmark and checks live in examples/parquet-bench.

--- columns 1:1

# Parquet reads every common codec, in pure Scala, everywhere

| Codec {nowrap} | Write {nowrap} | Pure-Scala decoder on the JVM |
|---|---|---|
| **SNAPPY** (default) | ✓ | ~80–90% of snappy-java |
| **ZSTD** | ✓ levels 1–22 | 86–89% of zstd-jni |
| **LZ4_RAW**, LZ4 | LZ4_RAW | 2.5–2.8× faster than before |
| **GZIP** | ✓ | the platform's zlib |
| **BROTLI** | read only | |
{.small}

=== col

```chart {h=250}
type: horizontal-bar
x: [Uni before, Uni now, zstd-jni (native)]
series:
  MB/s: [812, 1376, 1548]
highlight: Uni now
labels: true
x_axis_title: "ZSTD decode, TPC-H lineitem pages, MB/s"
```

=== row

Every codec runs on every platform, the browser included, with **no JNI**.{.takeaway}

=== notes
Chart: lineitem pages written at ZSTD level 3, MB/s of output, best of 25 rounds, median of three JVM runs (PR #1271). From docs/cloud/parquet.md ("What Is Supported") and the decoder PRs: Snappy #1187 and #1291 (two-tag loop, 22-30% faster, ~77-90% of snappy-java), ZSTD #1271 (1.5-1.9x faster, 86-89% of zstd-jni), LZ4 #1270 (2.5-2.8x faster). Apple M5 Pro, JDK 25. On the JVM, adding snappy-java makes SNAPPY pages decode with its native library, about 1.5x faster; set wvlet.uni.snappy.useSnappyJava=false to keep the Scala decoder. GZIP uses zlib on the JVM, Native, and Node.js, so browsers can't write GZIP. ZSTD compression at level 3 runs at about 75-79% of zstd-jni (#1582). Decompressors and protocol readers are fuzzed (#1211, #1214). Not supported: LZO, modular encryption, the ALP encoding.

---

# With Weaver, the reader's type decides the schema

```react {h=400}
export default function WeaverSchemaOnRead() {
  const mono = { fontFamily: 'JetBrains Mono, ui-monospace, monospace', fontSize: 15 };
  const conv = '#e0702e';
  const chip = (txt, opts = {}) => (
    <div style={{ ...mono, padding: '10px 14px', borderRadius: 10,
      background: opts.ghost ? 'transparent' : palette.card, border: `1px ${opts.ghost ? 'dashed' : 'solid'} ${opts.color || palette.line}`,
      color: opts.muted ? palette.muted : palette.fg, textDecoration: opts.strike ? 'line-through' : 'none' }}>{txt}</div>
  );
  const link = (label, tone) => (
    <div className="flex flex-col items-center justify-center" style={{ color: tone || palette.accent }}>
      <div style={{ fontSize: 12.5, fontWeight: 650, minHeight: 16, whiteSpace: 'nowrap' }}>{label}</div>
      <div style={{ width: '100%', height: 2, background: tone || palette.accent, position: 'relative' }}>
        <span style={{ position: 'absolute', right: -4, top: -9, fontSize: 16 }}>▶</span>
      </div>
    </div>
  );
  const v = (x) => <b style={{ color: conv }}>{x}</b>;
  const rows = [
    [chip(<>"user_name": "aina"</>), link('name: snake_case → camelCase'), chip(<>userName: String = "aina"</>)],
    [chip(<>"age": {v('"30"')}</>), link('value: String → Int', conv), chip(<>age: Int = {v('30')}</>, { color: conv })],
    [chip(<>"active": {v('"yes"')}</>), link('value: "yes" / "on" / "1" → true', conv), chip(<>active: Boolean = {v('true')}</>, { color: conv })],
    [chip(<>"debug": true</>, { muted: true, strike: true }), link('unknown key: skipped', palette.muted), chip('—', { ghost: true, muted: true })],
    [chip('(no key)', { ghost: true, muted: true }), link('missing: default or None', palette.muted), chip('tags: Seq[String] = Seq.empty', { color: palette.accent })],
  ];
  const label = { fontWeight: 650, color: palette.muted, fontSize: 13.5, letterSpacing: '.08em' };
  return (
    <div style={{ color: palette.fg }}>
      <div className="grid" style={{ gridTemplateColumns: '0.95fr 1fr 1.15fr', columnGap: 16, rowGap: 10, alignItems: 'center' }}>
        <div style={label}>INCOMING DATA (ANY FORMAT)</div>
        <div />
        <div style={label}>case class User(...) derives Weaver</div>
        {rows.flat().map((c, i) => <div key={i}>{c}</div>)}
      </div>
    </div>
  );
}
```

One `derives Weaver`, **the same rules** for JSON, MessagePack, Parquet, RPC, and MCP.{.takeaway}

=== notes
Verified in CaseClassWeaver and PrimitiveWeaver: keys match fields by canonical name (user_name, user-name, UserName all fill userName); unknown keys are skipped; missing fields take their default, or None for Option, else "Missing required field". Values convert across types: a numeric string reads as Int/Long/Double, a number reads as String, "true/1/yes/on" and "false/0/no/off" read as Boolean, a whole double reads as Int. Conversions that can't succeed (e.g. "abc" to Int) are errors, and nil for a non-Option field is an error. Parquet's readAs matches columns to fields the same way.

--- columns 3:2

# Standard text formats, decoded by the same `derives Weaver`

```scala reset
case class ServerConfig(name: String, port: Int = 8080)
  derives Weaver

YAML.fromYaml[ServerConfig]("name: api")
// ServerConfig(api, 8080)

case class Person(name: String, age: Int) derives Weaver
CSV.read[Person]("name,age\nAlice,30\n")

Markdown.toHtml("- [x] Add a **YAML** parser")

Cron.parse("30 9 * * 1-5").describe
// At 09:30, Monday through Friday
```

=== col

- **JSON and MessagePack** in the core
- **YAML 1.2**, plus Markdown frontmatter
- **Markdown**: CommonMark and GFM to HTML
- **CSV and TSV**, streamed from large files
- **Cron**: next runs, in plain English

Syntax errors point at the **line and column**.{.takeaway}

=== notes
From docs/text/. All in pure Scala on JVM, Scala.js, and Scala Native, with no extra dependencies; the text parsers share wvlet.uni.text.parser (LineReader, ScannerBase). YAML reads into the same JSONValue tree as JSON. Text parsers throw TextParseException with the offset, and the message gives the line and column; YAML and cron also show the source line with a caret. Parsing Markdown never fails.

--- section {show}

# Reactive *streams*

---

# Operators transform and combine streams

```react {h=470}
export default function OpsCombine() {
  const mono = { fontFamily: 'JetBrains Mono, ui-monospace, monospace' };
  const warn = '#e0702e';
  const Lane = ({ items = [], end, label, faded }) => (
    <div className="flex items-center gap-2" style={{ height: 34, opacity: faded ? .55 : 1 }}>
      <div style={{ width: 34, fontSize: 11, color: palette.muted, ...mono, textAlign: 'right' }}>{label}</div>
      <div style={{ position: 'relative', flex: 1, height: 34 }}>
        <div style={{ position: 'absolute', left: 0, right: 0, top: 16, height: 2, background: palette.line }} />
        {items.map(([t, v, kind], i) => {
          const st = { position: 'absolute', left: `calc(${t * 9}% )`, top: 3, minWidth: 28, height: 28, padding: '0 6px', boxSizing: 'border-box', borderRadius: 999,
            display: 'flex', alignItems: 'center', justifyContent: 'center', ...mono, fontSize: 12, fontWeight: 700, background: palette.accent, color: '#fff' };
          if (kind === 'in') Object.assign(st, { background: '#a3a59f' });
          if (kind === 'x') Object.assign(st, { background: 'transparent', color: warn, border: `2px solid ${warn}` });
          if (kind === 'ghost') Object.assign(st, { background: 'transparent', color: palette.muted, border: `2px dashed ${palette.line}`, textDecoration: 'line-through' });
          return <div key={i} style={st}>{v}</div>;
        })}
        {end != null && <div style={{ position: 'absolute', left: `${end * 9}%`, top: 6, width: 3, height: 22, background: palette.fg, borderRadius: 2 }} />}
      </div>
    </div>
  );
  const Card = ({ name, code, children }) => (
    <div style={{ background: palette.card, border: `1px solid ${palette.line}`, borderRadius: 14, padding: '10px 14px 8px' }}>
      <div className="flex items-baseline justify-between" style={{ marginBottom: 4 }}>
        <div style={{ ...mono, fontWeight: 700, fontSize: 15, color: palette.accent }}>{name}</div>
        <div style={{ ...mono, fontSize: 11.5, color: palette.muted }}>{code}</div>
      </div>
      {children}
    </div>
  );
  return (
    <div className="grid grid-cols-3 gap-3" style={{ color: palette.fg }}>
      <Card name="map" code="xs.map(_ * 10)">
        <Lane label="in" items={[[1, '1', 'in'], [4, '2', 'in'], [7, '3', 'in']]} end={9.5} />
        <Lane label="out" items={[[1, '10'], [4, '20'], [7, '30']]} end={9.5} />
      </Card>
      <Card name="filter" code="xs.filter(_ % 2 == 0)">
        <Lane label="in" items={[[0.5, '1', 'in'], [3, '2', 'in'], [5.5, '3', 'in'], [8, '4', 'in']]} end={9.5} />
        <Lane label="out" items={[[3, '2'], [8, '4']]} end={9.5} />
      </Card>
      <Card name="take" code="xs.take(2)">
        <Lane label="in" items={[[1, '1', 'in'], [4, '2', 'in'], [7, '3', 'ghost']]} />
        <Lane label="out" items={[[1, '1'], [4, '2']]} end={5.6} />
      </Card>
      <Card name="zip" code="a.zip(b): waits for pairs">
        <Lane label="a" items={[[0.5, '1', 'in'], [2, '2', 'in'], [6, '3', 'in']]} />
        <Lane label="b" items={[[1.5, 'x', 'in'], [5, 'y', 'in'], [7.5, 'z', 'in']]} />
        <Lane label="out" items={[[1.5, '1x'], [5, '2y'], [7.5, '3z']]} />
      </Card>
      <Card name="join" code="x.join(y): latest of each">
        <Lane label="x" items={[[0.5, '1', 'in'], [4, '10', 'in']]} />
        <Lane label="y" items={[[1.5, '2', 'in'], [7, '20', 'in']]} />
        <Lane label="out" items={[[1.5, '1,2'], [4, '10,2'], [7, '10,20']]} />
      </Card>
      <Card name="concat" code="first.concat(second)">
        <Lane label="1st" items={[[0.5, '1', 'in'], [2, '2', 'in']]} end={3.2} />
        <Lane label="2nd" items={[[4.5, '3', 'in'], [6.5, '4', 'in']]} end={8} />
        <Lane label="out" items={[[0.5, '1'], [2, '2'], [4.5, '3'], [6.5, '4']]} end={8} />
      </Card>
    </div>
  );
}
```

Gray: input · teal: output · bar: completion{.small .muted}

Each operator is a **description** until something subscribes.{.takeaway}

=== notes
Marble diagrams: gray marbles are inputs, teal marbles are outputs, a vertical bar is completion. `take(n)` completes after n values and cancels its upstream. `zip` pairs values in order and waits for both; `join` emits the latest pair whenever either source changes (use `Rx.computed` for state). `concat` starts the second stream only after the first completes.

---

# Search as you type in one line with time and async operators

```react {h=380}
export default function OpsTime() {
  const mono = { fontFamily: 'JetBrains Mono, ui-monospace, monospace' };
  const warn = '#e0702e';
  const Lane = ({ items = [], end, label, faded }) => (
    <div className="flex items-center gap-2" style={{ height: 34, opacity: faded ? .55 : 1 }}>
      <div style={{ width: 34, fontSize: 11, color: palette.muted, ...mono, textAlign: 'right' }}>{label}</div>
      <div style={{ position: 'relative', flex: 1, height: 34 }}>
        <div style={{ position: 'absolute', left: 0, right: 0, top: 16, height: 2, background: palette.line }} />
        {items.map(([t, v, kind], i) => {
          const st = { position: 'absolute', left: `calc(${t * 9}% )`, top: 3, minWidth: 28, height: 28, padding: '0 6px', boxSizing: 'border-box', borderRadius: 999,
            display: 'flex', alignItems: 'center', justifyContent: 'center', ...mono, fontSize: 12, fontWeight: 700, background: palette.accent, color: '#fff' };
          if (kind === 'in') Object.assign(st, { background: '#a3a59f' });
          if (kind === 'x') Object.assign(st, { background: 'transparent', color: warn, border: `2px solid ${warn}` });
          if (kind === 'ghost') Object.assign(st, { background: 'transparent', color: palette.muted, border: `2px dashed ${palette.line}`, textDecoration: 'line-through' });
          return <div key={i} style={st}>{v}</div>;
        })}
        {end != null && <div style={{ position: 'absolute', left: `${end * 9}%`, top: 6, width: 3, height: 22, background: palette.fg, borderRadius: 2 }} />}
      </div>
    </div>
  );
  const Card = ({ name, code, children }) => (
    <div style={{ background: palette.card, border: `1px solid ${palette.line}`, borderRadius: 14, padding: '10px 14px 8px' }}>
      <div className="flex items-baseline justify-between" style={{ marginBottom: 4 }}>
        <div style={{ ...mono, fontWeight: 700, fontSize: 15, color: palette.accent }}>{name}</div>
        <div style={{ ...mono, fontSize: 11.5, color: palette.muted }}>{code}</div>
      </div>
      {children}
    </div>
  );
  return (
    <div className="grid grid-cols-2 gap-3" style={{ color: palette.fg }}>
      <Card name="debounce" code="q.debounce(300, ms): after typing stops">
        <Lane label="in" items={[[0.3, 'u', 'in'], [1.2, 'un', 'in'], [2.2, 'uni', 'in'], [7, 'rx', 'in']]} />
        <Lane label="out" items={[[5, 'uni'], [9.3, 'rx']]} />
      </Card>
      <Card name="throttleFirst" code="clicks.throttleFirst(500, ms): no double-clicks">
        <Lane label="in" items={[[0.5, '●', 'in'], [1.5, '●', 'in'], [2.5, '●', 'in'], [6.5, '●', 'in'], [7.5, '●', 'in']]} />
        <Lane label="out" items={[[0.5, '●'], [6.5, '●']]} />
      </Card>
      <Card name="flatMap" code="q.flatMap(search): a new query cancels the old">
        <Lane label="q" items={[[0.5, 'uni', 'in'], [4, 'rx', 'in']]} />
        <Lane label="old" items={[[2, '…'], [5, 'r1', 'ghost']]} faded />
        <Lane label="out" items={[[6.5, 'r2']]} />
      </Card>
      <Card name="timeout + recoverWith" code="send(r).timeout(5s).recoverWith(cached)">
        <Lane label="send" items={[[8.5, 'late', 'ghost']]} />
        <Lane label="out" items={[[5, '✕', 'x'], [6.5, 'cache']]} end={7.8} />
      </Card>
    </div>
  );
}
```

```scala reset
val results = query.debounce(300, TimeUnit.MILLISECONDS).flatMap(q => search(q))
```

=== notes
debounce emits the last value once the stream has been quiet for the given time; each new value restarts the wait. throttleFirst emits the first value in each window (double-click protection); throttleLast/sample emits the last in each window. flatMap: a new input value cancels the inner stream still running, which is exactly what search-as-you-type needs (the stale result never arrives). timeout ends the stream with OnFailure(Rx.TimeoutException) and cancels its source; recoverWith continues with a fallback stream. Inside flatMap, recover on the inner stream so one timeout doesn't end the whole stream.

---

# One bad value shouldn't end your stream

```react {h=330}
export default function ErrorLanes() {
  const err = '#e0702e';
  const mono = { fontFamily: 'JetBrains Mono, ui-monospace, monospace' };
  const dot = (label, kind) => {
    const base = { width: 54, height: 54, borderRadius: 999, display: 'flex', alignItems: 'center', justifyContent: 'center', ...mono, fontSize: 16, fontWeight: 700 };
    if (kind === 'next') return <div style={{ ...base, background: palette.accent, color: '#fff' }}>{label}</div>;
    if (kind === 'error') return <div style={{ ...base, background: 'rgba(224,112,46,.14)', color: err, border: `2px solid ${err}` }}>✕</div>;
    if (kind === 'lost') return <div style={{ ...base, border: `2px dashed ${palette.line}`, color: palette.muted }}>{label}</div>;
    return null;
  };
  const end = (label, tone) => (
    <div className="flex flex-col items-center" style={{ color: tone, fontWeight: 700 }}>
      <div style={{ width: 4, height: 54, background: tone, borderRadius: 2 }} />
      <div style={{ ...mono, fontSize: 12, marginTop: 4 }}>{label}</div>
    </div>
  );
  const lane = (title, sub, items) => (
    <div style={{ background: palette.card, border: `1px solid ${palette.line}`, borderRadius: 14, padding: '14px 18px', marginBottom: 14 }}>
      <div className="flex items-baseline gap-3 mb-2">
        <div style={{ fontWeight: 700, fontSize: 17, color: palette.fg }}>{title}</div>
        <div style={{ fontSize: 14, color: palette.muted }}>{sub}</div>
      </div>
      <div className="flex items-center" style={{ position: 'relative' }}>
        <div style={{ position: 'absolute', left: 0, right: 0, top: 27, height: 2, background: palette.line }} />
        <div className="flex items-start gap-10" style={{ position: 'relative', paddingLeft: 12 }}>{items}</div>
      </div>
    </div>
  );
  return (
    <div style={{ color: palette.fg }}>
      <div style={{ ...mono, fontSize: 15, marginBottom: 12, color: palette.muted }}>Rx.fromSeq(Seq("1", "x", "3")).map(_.toInt)</div>
      {lane('Traditional Rx', 'every error ends the stream', [dot('1', 'next'), dot('x', 'error'), end('onError: ended', err), dot('3', 'lost'), <div style={{ alignSelf: 'center', color: palette.muted, fontSize: 14 }}>"3" never arrives</div>])}
      {lane('Uni', 'OnError reports it, and the stream goes on', [dot('1', 'next'), dot('x', 'error'), dot('3', 'next'), end('OnCompletion', palette.accent)])}
    </div>
  );
}
```

A bad value is **one event**, not the end of the stream.{.takeaway}

=== notes
Uni's events follow R3 for .NET (Cysharp), which also separates errors a stream continues past from the end of a stream. In ReactiveX (RxJava), every error ends the stream; a long-lived UI binding or event pipeline then has to be re-subscribed. In Uni a uni-dom binding logs the error and renders the next value.

--- columns 1:1

# Four events, with recoverable errors and at most one end

| Uni | R3 | RxJava |
|---|---|---|
| `OnNext(v)` | `OnNext(v)` | `onNext(v)` |
| **`OnError(e)`**, goes on | `OnErrorResume(e)` | none |
| `OnCompletion` | `OnCompleted(Success)` | `onComplete()` |
| **`OnFailure(e)`**, ends | `OnCompleted(Failure(e))` | `onError(e)` |
{.small}

Every stream follows `(OnNext | OnError)* (OnCompletion | OnFailure)?`{.muted}

=== col

```scala reset
RxRunner.runContinuously(stream) {
  case OnNext(v)    => show(v)
  case OnError(e)   => warn(e)    // keeps going
  case OnCompletion => done()
  case OnFailure(e) => alert(e)   // the end
}

// A request where the first error is the answer
RxRunner.run(request) {
  case OnNext(v)    => reply(v)
  case OnCompletion => ()
  case OnFailure(e) => refuse(e)  // no OnError case
}
```

=== notes
`recover` handles both kinds: for an OnError it emits the replacement and the stream goes on; for an OnFailure it emits the replacement and completes. `RxRunner.run` gives ReactiveX's behavior by delivering the first error as the end, and its handler type has no OnError case, so the compiler checks three cases. `run`, `runOnce`, and `runContinuously` share one runner, so operators behave the same way whichever you use.

--- columns 1:1

# Handle each kind of error where it happens

### :refresh-cw: OnError means a step failed
- **From** a throwing `map` or a bad parse
- **The stream goes on**
- **`recover`** swaps in a value

=== col

### :octagon-x: OnFailure means the source failed
- **From** a failed future or `timeout`
- **The stream ends**, once
- **`recoverWith`** switches to a fallback

=== row

```scala reset
// One slow request must not end the stream of replies: recover inside flatMap
val replies = requests.flatMap { r =>
  send(r).timeout(5, TimeUnit.SECONDS)
    .recoverWith { case _: Rx.TimeoutException => cached(r) }
}
```

=== notes
subscribe logs an OnError, and a UI binding renders the next value. On an OnFailure, recover emits a value and then completes.
The key habit for long-running streams: a failure of an inner stream of flatMap (or a source of merge) ends the whole operator, so recover on the inner stream to keep going with the next input. `tapOnFailure` observes errors for logging; `transformFailure` maps an error type to another. `RxRunner.runContinuously` lets a handler see every OnError and the final OnEnd.

--- columns 1:1

# Change an `Rx.variable`, and the UI updates

```scala js reset
val count   = Rx.variable(0)
val doubled = Rx.computed(count)(_ * 2)

div(
  span(count.map(c => s"count = ${c}")),
  span(doubled.map(d => s"doubled = ${d}")),
  button(
    onclick -> { () => count.update(_ + 1) },
    "+1"
  )
)
```

=== col

```react {h=330}
export default function VariableFlow() {
  const mono = { fontFamily: 'JetBrains Mono, ui-monospace, monospace' };
  const node = (title, sub, accent) => (
    <div style={{ background: accent ? 'linear-gradient(135deg, #006674, #00a2b7)' : palette.card, color: accent ? '#fff' : palette.fg,
      border: accent ? 'none' : `1px solid ${palette.line}`, borderRadius: 14, padding: '10px 16px', textAlign: 'center',
      boxShadow: accent ? '0 16px 30px -16px rgba(0,100,115,.6)' : 'none' }}>
      <div style={{ ...mono, fontWeight: 700, fontSize: 16 }}>{title}</div>
      <div style={{ fontSize: 13, opacity: accent ? .9 : 1, color: accent ? '#fff' : palette.muted }}>{sub}</div>
    </div>
  );
  const down = (label) => (
    <div className="flex flex-col items-center" style={{ color: palette.accent, margin: '4px 0' }}>
      <div style={{ width: 2, height: 16, background: palette.accent }} />
      {label && <div style={{ fontSize: 12.5, fontWeight: 650 }}>{label}</div>}
      <div style={{ fontSize: 13, lineHeight: 1 }}>▼</div>
    </div>
  );
  return (
    <div className="flex flex-col items-center" style={{ color: palette.fg }}>
      {node('click "+1"', 'an event from a person, a server, or a timer')}
      {down('count := 3')}
      {node('count: RxVar[Int]', 'holds the current value, notifies on change', true)}
      {down('notifies every subscriber')}
      <div className="grid grid-cols-3 gap-2" style={{ width: '100%' }}>
        {node('count = 3', 'span')}
        {node('doubled = 6', 'Rx.computed')}
        {node('any Rx', 'RPC call, log, chart')}
      </div>
    </div>
  );
}
```

=== row

The variable is **the one source of truth**, so there are no listeners to manage.{.takeaway}

=== notes
An Rx.variable sends its current value to each new subscriber, then each new value; setting the same value again sends nothing. `Rx.computed` derives state from variables: it runs once per change however many subscribers, and subscribers never see a mix of old and new inputs (glitch-free). Keep state that changes together in one variable (a case class) and update it with `update(_.copy(...))`. The same variables drive UI bindings, RPC streams, and data pipelines; the Lean models check the event rules.

--- section {show}

# UI for the *web and desktop*

---

# DomRenderer updates only the DOM an `Rx` owns, with no virtual DOM

```react {h=360}
export default function DomRendererView() {
  const mono = { fontFamily: 'JetBrains Mono, ui-monospace, monospace', fontSize: 14 };
  const hot = '#e0702e';
  const box = { background: palette.card, border: `1px solid ${palette.line}`, borderRadius: 14, padding: '14px 16px', flex: 1 };
  const head = (t, sub) => (<div style={{ marginBottom: 10 }}><div style={{ fontWeight: 700, fontSize: 17 }}>{t}</div><div style={{ fontSize: 13.5, color: palette.muted }}>{sub}</div></div>);
  const n = (txt, kind) => {
    const st = { ...mono, padding: '6px 10px', borderRadius: 8, marginBottom: 6, border: `1px solid ${palette.line}`, background: 'transparent', color: palette.fg };
    if (kind === 'marker') Object.assign(st, { border: `1px dashed ${palette.accent}`, color: palette.accent, fontSize: 12, padding: '3px 10px' });
    if (kind === 'hot') Object.assign(st, { border: `2px solid ${hot}`, background: 'rgba(224,112,46,.10)' });
    if (kind === 'new') Object.assign(st, { border: `2px solid ${palette.accent}`, background: 'rgba(0,160,180,.10)' });
    if (kind === 'gone') Object.assign(st, { color: palette.muted, textDecoration: 'line-through', borderStyle: 'dashed' });
    return <div style={st}>{txt}</div>;
  };
  const row = (k, label, kind, note) => (
    <div className="flex items-center gap-2">
      <div style={{ flex: 1 }}>{n(<>{`<li key="${k}">`} {label}</>, kind)}</div>
      <div style={{ width: 96, fontSize: 12.5, fontWeight: 650, color: kind === 'new' ? palette.accent : kind === 'gone' ? palette.muted : palette.fg, marginBottom: 6 }}>{note}</div>
    </div>
  );
  return (
    <div className="flex gap-4" style={{ color: palette.fg }}>
      <div style={box}>
        {head('An Rx section', 'span(count.map(c => s"count = ${c}"))')}
        {n('<h1> Inbox')}
        {n('◂ section start', 'marker')}
        {n(<>{'<span>'} count = 3 <b style={{ color: hot }}>→ 4</b></>, 'hot')}
        {n('section end ▸', 'marker')}
        {n('<button> +1')}
        <div style={{ fontSize: 13.5, marginTop: 6 }}>On a change, only the nodes <b>between the two markers</b> are replaced. The heading and button are untouched.</div>
      </div>
      <div style={box}>
        {head('A keyed list', 'ul(messages.each(_.id)(m => li(m.text)))')}
        <div style={{ fontSize: 13, color: palette.muted, marginBottom: 6, ...mono }}>keys [a, b, c] → [c, a, d]</div>
        {row('c', 'meeting at 3', 'keep', 'kept, moved')}
        {row('a', 'hello', 'keep', 'kept, moved')}
        {row('d', 'new message', 'new', 'rendered')}
        {row('b', 'old draft', 'gone', 'removed')}
        <div style={{ fontSize: 13.5, marginTop: 6 }}>Rows that stay <b>keep their DOM nodes</b>, so focus, scroll, and animations survive.</div>
      </div>
    </div>
  );
}
```


=== notes
`renderTo` returns a `Cancelable` that removes listeners and `Rx` subscriptions together. The section and keyed-list rules are modeled in Lean and replayed in Chromium.
uni-dom has no virtual DOM and no template language: an Rx embedded in markup becomes a section, two empty text nodes in the parent with its content between them. On each emission the renderer clears the section and renders the new value at the section's anchor. `each` gives the list and each item a pair of markers; it renders new keys, removes gone keys, re-renders items whose value changed (!=), and moves the rest into order. `eachRx` keeps a row rendered once and passes an Rx of its later values. DomRender.lean states the invariant "everything a value renders lands at its anchor, inside its section"; DomRenderSpecTest checks node identity in Chromium.

--- columns 2:3

# The UI Gallery shows every component live, beside the code that renders it

- **Live examples** beside their code, and what an **agent** sees
- **UI and code linked**: hover either side to find the other
- **Events, API, and accessibility** checks
- **Built with uni-ui itself**

=== col

![UI Gallery: the Button page in Split view](images/uni-gallery-1280x640.png){round shadow}

[wvlet.org/uni/gallery](https://wvlet.org/uni/gallery/index.html){.small .muted}

=== notes
From docs/dom/gallery.md. Each example is one inline def between `// #region <page>/<example>` markers in examples/ui-gallery, so the page shows exactly the code that renders the preview. The Rx group draws each stream's events on a timeline as you click and type (the operator diagrams earlier come from the same idea). The Accessibility tab runs checkPattern, the WAI-ARIA check uni-ui's own tests use. ⌘K searches components and examples.

--- columns 1:1

# A code editor and accessible forms come with `uni-ui`

```scala js reset
val query = Rx.variable("select * from orders")
val limit = Rx.variable(100.0)
val zone  = Rx.variable(Option.empty[String])

div(
  CodeEditor(query)
    .withLanguage(Language.sql)
    .withLineNumbers()
    .withKeyBinding("Mod-Enter", () => run(query.get)),
  Field("Limit", NumberInput(limit).withRange(1, 1000)),
  Field("Time zone", Combobox(zone,
    options = zones, optionLabel = z => z))
)
```

=== col

![The CodeEditor completion list in the UI Gallery](images/code-editor-completion.png){round shadow}

- **`CodeEditor`**: colors, completion, hover, find, folding
- **Form controls**: `Combobox`, `Slider`, `Switch`, and more
- **`Field`** ties labels, hints, and errors to a control

=== notes
From docs/dom/code-editor.md and docs/dom/controls.md. CodeEditor is written in Scala with no JavaScript dependency and draws only the lines near the view, so documents of tens of thousands of lines stay responsive. Completion and hover come from a LanguageSupport that returns an Rx, so the answer can come from a compiler in the page or from a server. Folding is for read-only editors. NumberInput takes an exact number, Slider a rough one; Combobox searches a long list, also one that a server returns. Field links the label, hint, and error to the control for screen readers.

--- columns 1:1

# Electron packages the same UI and RPC services as a desktop app

1. **Renderer**: Scala.js UI
2. **Preload** bridge
3. **Main**: RPCRouter
{.steps}

```scala js reset
// Main process: the router the HTTP server uses
ElectronRPCServer.serve(ipcMain, RPCRouter.of[Api](impl))
```

- **No HTTP server**, no open ports
- **Same trait, same client** as HTTP RPC

=== col

![Uni Harness: a chat workspace that runs as an Electron app and in the browser](images/uni-harness-light.png){round shadow}

**Uni Harness**: one app, desktop and web{.small .muted}

=== notes
From docs/http/electron.md (Scala.js only, package wvlet.uni.electron) and examples/uni-harness. The renderer calls ElectronRenderer.install() and then uses the ordinary Http.client async client; the preload forwards with ipcRenderer.invoke; the main process dispatches through the transport-neutral RPCDispatcher. By default only top-level frames may call (others fail with PERMISSION_DENIED_U14); ElectronRPCServerConfig restricts callers further. Uni Harness picks IPC when window.uniRPC exists and fetch otherwise, and streams replies as RxStream: SSE over HTTP, a stream channel over IPC. A runnable reference app is in examples/electron-app, with a step-by-step tutorial in the docs.

--- section {show}

# *Control flow*

--- columns 3:2

# Retry and circuit breakers wrap any call, in plain Scala

```scala reset
import wvlet.uni.control.{Retry, ResultClass, CircuitBreaker}

// Back off and retry only what is worth retrying
val order = Retry
  .withBackOff(maxRetry = 3)
  .retryOn { case e: IllegalStateException =>
    ResultClass.retryableFailure(e)
  }
  .run { orders.track("A-1024") }

// Stop calling a service that keeps failing
val breaker = CircuitBreaker.withConsecutiveFailures(5)
val reply   = breaker.run { callExternalService() }
```

=== col

```mermaid {h=300}
flowchart TB
  C[Closed: calls flow]:::accent -->|failures exceed threshold| O[Open: reject at once]:::dark
  O -->|reset timeout| H[Half-open: try one call]
  H -->|success| C
  H -->|failure| O
```

- **Backoff**, retrying only what's retryable
- **Fail fast** while a dependency is down

=== notes
From the Control Flow pages (wvlet.uni.control). Retry also has `withJitter`; `Http.client` uses the same retry machinery (`withMaxRetry`, `noRetry`). Circuit breaker factories: `CircuitBreaker.default`, `withFailureThreshold`, `withConsecutiveFailures`, `alwaysClosed`; manual control with `open()`, `halfOpen()`, `close()`. A rate limiter is available on the JVM. `wvlet.uni.control.cache.Cache` keeps values with size limits (LRU) and expiry times, and the Rx `cache` operator keeps the last value of a stream.

--- columns 3:2

# Fibers, resources, and tasks give concurrency without an effect type

```scala reset
// Plain blocking code, run concurrently
val (user, orders) = Fiber.par(loadUser(id), loadOrders(id))
val pages   = Fiber.parMap(urls, maxConcurrency = 16)(fetch)
val fastest = Fiber.race(fetchFromPrimary(), fetchFromReplica())

// No fiber outlives its scope
Fiber.scope { s =>
  val a = s.fork(fetch(1))
  val b = s.fork(fetch(2))
  a.join() + b.join()
}

// Closed even when the body throws
Control.withResource(openConnection()) { conn => use(conn) }
```

=== col

- **Ordinary blocking code**: no monad, no plugin
- **Cheap**: virtual threads on the JVM
- **Structured**: a failure cancels the rest
- **`BackgroundTask`**: progress and cancel

=== notes
On Scala.js, use RxFiber and Rx.parallel, since the browser has one thread. Bodies call ordinary blocking APIs (sync HTTP, JDBC, files).
Fiber is on the JVM and Scala Native. Fibers run on RxScheduler.blocking, never on the compute pool, so a blocked fiber cannot starve CPU work. On the JVM each fiber is a virtual thread; Uni requires JDK 24 because on earlier JDKs a virtual thread that blocks inside synchronized pins its carrier. On Scala Native a fiber is a pooled OS thread. `fiber.cancel()` interrupts the thread; `join()` then throws FiberCancelledException. Control.withResources closes several resources in reverse order.

--- section {show}

# Testing on every *platform*

---

# Each layer of testing finds bugs the one below can't

| Layer {nowrap} | You write {w=26%} | UniTest does |
|---|---|---|
| **Unit** | `shouldBe`, `shouldMatch` | Runs on every platform |
| **Property** | A rule with `forAll` | Generates inputs, shrinks failures |
| **Fuzz** | Seed inputs | Mutates, reduces, keeps a corpus |
| **UI** | `mount`, `fireEvent` | Headless Chromium, ARIA checks |
| **Spec** | A Lean model | Proofs and generated cases |
{.small}



=== notes
`uni-test` needs no other dependency: generators, shrinking, and the fuzzer are built in, and it lives only in your `Test` scope.

--- columns 1:1

# Property tests state rules; fuzz tests break parsers

```scala reset
class ListLawsTest extends UniTest:
  test("reverse is an involution") {
    forAll { (xs: List[Int]) =>
      xs.reverse.reverse shouldBe xs
    }
  }
```

Generators make well-formed values. A failure shrinks to the smallest counterexample.{.muted}

=== col

```scala reset
class JSONFuzzTest extends UniTest:
  test("rejects invalid JSON cleanly") {
    fuzzString("json-parse")
      .withSeeds("""{"a":[1,true,null]}""")
      .withCorpusDir("src/test/resources/fuzz")
      .withExpectedCases {
        case _: JSONParseException =>
      } { s => JSON.parseAny(s) }
  }
```

Almost-valid input: truncated strings, lengths near `Int.MaxValue`, reserved bytes.{.muted}

=== notes
Fuzz runs in two phases: replay every seed and corpus file, then mutate (bit flips, boundary integers, inserts, deletes, splices, dictionary tokens). A crash is reduced by delta debugging and saved under target/fuzz with a replay seed (UNI_FUZZ_SEED).

--- columns 3:2

# UI components are tested in a real browser

```scala js reset
class CounterTest extends DomTestSupport:
  test("clicking +1 increments the counter") {
    val count = Rx.variable(0)
    val m = mount(
      div(
        span(count.map(c => s"count=${c}")),
        button(onclick -> { () => count.update(_ + 1) }, "+1")
      )
    )
    fireEvent.click(m.getByText("+1"))
    m.text shouldContain "count=1"
  }
```

=== col

- **Real DOM** in headless Chromium
- **Testing Library style** queries
- **WAI-ARIA checks** with `checkPattern`
- **Clean**: unmounted after each test

--- section {show}

# Proven with *Lean 4*

---

# Tests check examples; Lean proofs cover every input

- **16** models of Uni's semantics
- **271** theorems, checked on every PR
- **~4,700** generated test cases
- **0** runtime dependencies
{.stats}

1. **Model** the rules in Lean
2. **Prove** theorems about them
3. **Generate** test cases
4. **Replay** them in UniTest on every platform
{.steps}

=== notes
Lean 4 is a programming language and proof assistant. Here it is a spec and a test oracle, never a dependency: no published artifact and no sbt project uses it, and `./sbt test` replays the checked-in cases without Lean installed. Models cover Rx (completion, nested streams, live variables, pausing, the R3 event model), MessagePack bytes, the input bounds of decoders, HTTP/1.1 request framing, and DOM rendering.

--- columns 1:1

# A model is a small, executable spec in Lean

```react {h=441}
export default function LeanCode() {
  const code = "inductive REvent where\n  | next (v : Int)\n  | resume  -- OnError: the stream goes on\n  | done    -- OnCompletion\n  | failed  -- OnFailure: the end\n\n/-- `rx.take(n)`: completes right after the nth value -/\ndef take : Nat → List REvent → List REvent\n  | 0, _ => [.done]\n  | _ + 1, [] => []\n  | n + 1, .next v :: s => .next v :: take n s\n  | n + 1, .resume :: s => .resume :: take (n + 1) s\n  | _ + 1, e :: _ => [e]\n\ntheorem take_countNext_le (n : Nat) (s : List REvent) :\n    countNext (take n s) ≤ n := by\n  induction s generalizing n with ...";
  const KW = new Set(['inductive','def','theorem','where','by','with','induction','generalizing','cases','unfold','at','fun','match','let','have','show','simp','rw','exact','structure','namespace','open','deriving','if','then','else']);
  const C = { comment: '#8fb4ba', keyword: '#3ee8f7', type: '#ff8fd0', title: '#7fb6ff', number: '#ffb84d', code: '#b5f56a', op: '#f4fbfc' };
  const tok = /(\/-[\s\S]*?-\/|--[^\n]*)|(`[^`\n]*`)|\b(\d+)\b|([A-Za-z_][\w']*)|([^\w\s`]+|\s+)/g;
  const out = []; let m, prev = '', i = 0;
  while ((m = tok.exec(code))) {
    const [t, com, bq, num, id] = m;
    let color = null, weight;
    if (com) {
      // doc comments may hold `code` spans
      com.split(/(`[^`]*`)/).forEach((part, j) => out.push(<span key={i++} style={{ color: part.startsWith('`') ? C.code : C.comment, fontStyle: 'italic' }}>{part}</span>));
      continue;
    }
    if (bq) color = C.code;
    else if (num) color = C.number;
    else if (id) {
      if (KW.has(id)) color = C.keyword;
      else if (prev === 'def' || prev === 'theorem' || prev === 'inductive') { color = C.title; weight = 600; }
      else if (/^[A-Z]/.test(id)) color = C.type;
      prev = id;
    }
    out.push(<span key={i++} style={{ color: color || C.op, fontWeight: weight }}>{t}</span>);
  }
  return (
    <div style={{ position: 'relative', background: '#0e2f3a', borderRadius: 14, padding: '30px 20px 16px', color: '#f4fbfc',
      boxShadow: '0 0 0 1px rgba(16,193,208,.12), 0 18px 36px -20px rgba(4,40,46,.7)' }}>
      <div style={{ position: 'absolute', top: 9, right: 14, font: '650 10px "JetBrains Mono", monospace', letterSpacing: '.14em', color: '#5fd6e2', opacity: .75 }}>LEAN 4</div>
      <pre style={{ margin: 0, font: '15px/1.55 "JetBrains Mono", ui-monospace, monospace', whiteSpace: 'pre', background: 'none', color: 'inherit' }}>{out}</pre>
    </div>
  );
}
```

=== col

- **A stream is a trace** of events
- **An operator is a function** on traces
- **Theorems state the docs' rules**, such as `take(n)` emits at most n values
- **Small on purpose**: no concurrency in most models
- **Checked** by Lean's kernel

=== notes
From spec/lean/UniSpec/RxR3.lean and RxR3Ops.lean (lightly trimmed). The four events are Uni's: resume is OnError, done is OnCompletion, failed is OnFailure. Other theorems in these files: take_passes_resume, observe_wellFormed (nothing follows a terminal event), flatMap_nested_failed, recoverWith_waits_for_recovery. Rx.lean has the simpler three-event view of `RxRunner.run`, where the first error ends the stream. When a theorem no longer holds, the rule it states changed, so the docs page that states it must change too.

--- columns 1:1

# Lean generates the test cases, and every platform replays them

```scala skip
// Generated by `lake exe gen-rx-cases`
object RxSpecCases:
  // input | operators | what RxRunner.run delivers
  // C: OnCompletion, E: an error, which ends the run
  val cases: Seq[String] = Seq(
    "1 2 3 C | even   | 2 C",
    "1 2 3 E | even   | 2 E",
    "1 E     | take:0 | C",
    ...
```

```scala skip
class RxSpecTest extends UniTest:
  // feed each input into Rx.queue, apply the operators,
  // and compare with what the model computed
```

=== col

| Suite {nowrap} | Cases | Runs on |
|---|--:|---|
| Rx: nested, live, R3, pause | 3,326 | JVM, JS, Native |
| Decoder input bounds | 618 | JVM, JS, Native |
| MessagePack bytes | 266 | JVM, JS, Native |
| HTTP request framing | 169 | JVM, Native |
| DOM rendering | 370 | Chromium |
{.small}

- **Out-of-date cases fail CI**
- **No Lean needed** to run `./sbt test`

=== notes
Workflow when behavior changes on purpose: change the model first, re-prove the theorems, run `lake exe gen-...`, and commit the regenerated Scala file with the change. A failing spec test then shows exactly where the Scala code disagrees with the new rule. These cases come from Rx.lean and run through `RxRunner.run`: C = OnCompletion, and E = an error, which `run` delivers as the end, OnFailure. The R3 cases (RxR3SpecCases) also run through `runContinuously`, where E = OnError and F = OnFailure.

--- columns 3:2

# A proof against HTTP request smuggling

```react {h=269}
export default function LeanCode() {
  const code = "/-- If Uni's reader keeps the connection open after a\nrequest, every lenient parser in the family rejects the\nhead or frames it the same way. -/\ntheorem no_smuggling (lim : Limits) (s : Bytes)\n    (r : Nat × Framing) (o : Opts)\n    (h : readerFraming lim s = some r) :\n    agrees r o s = true := by\n  unfold readerFraming at h\n  cases hh : readHead lim s with ...";
  const KW = new Set(['inductive','def','theorem','where','by','with','induction','generalizing','cases','unfold','at','fun','match','let','have','show','simp','rw','exact','structure','namespace','open','deriving','if','then','else']);
  const C = { comment: '#8fb4ba', keyword: '#3ee8f7', type: '#ff8fd0', title: '#7fb6ff', number: '#ffb84d', code: '#b5f56a', op: '#f4fbfc' };
  const tok = /(\/-[\s\S]*?-\/|--[^\n]*)|(`[^`\n]*`)|\b(\d+)\b|([A-Za-z_][\w']*)|([^\w\s`]+|\s+)/g;
  const out = []; let m, prev = '', i = 0;
  while ((m = tok.exec(code))) {
    const [t, com, bq, num, id] = m;
    let color = null, weight;
    if (com) {
      // doc comments may hold `code` spans
      com.split(/(`[^`]*`)/).forEach((part, j) => out.push(<span key={i++} style={{ color: part.startsWith('`') ? C.code : C.comment, fontStyle: 'italic' }}>{part}</span>));
      continue;
    }
    if (bq) color = C.code;
    else if (num) color = C.number;
    else if (id) {
      if (KW.has(id)) color = C.keyword;
      else if (prev === 'def' || prev === 'theorem' || prev === 'inductive') { color = C.title; weight = 600; }
      else if (/^[A-Z]/.test(id)) color = C.type;
      prev = id;
    }
    out.push(<span key={i++} style={{ color: color || C.op, fontWeight: weight }}>{t}</span>);
  }
  return (
    <div style={{ position: 'relative', background: '#0e2f3a', borderRadius: 14, padding: '30px 20px 16px', color: '#f4fbfc',
      boxShadow: '0 0 0 1px rgba(16,193,208,.12), 0 18px 36px -20px rgba(4,40,46,.7)' }}>
      <div style={{ position: 'absolute', top: 9, right: 14, font: '650 10px "JetBrains Mono", monospace', letterSpacing: '.14em', color: '#5fd6e2', opacity: .75 }}>LEAN 4</div>
      <pre style={{ margin: 0, font: '15px/1.55 "JetBrains Mono", ui-monospace, monospace', whiteSpace: 'pre', background: 'none', color: 'inherit' }}>{out}</pre>
    </div>
  );
}
```

=== col

- **Smuggling**: two parsers disagree where a request ends
- **64 lenient parsers** model real proxies
- **Proven for every input**

=== notes
Also proven: bytes after a decided outcome never change it, and size limits bound a head. The lenient parsers accept bare LF, spaces before the colon, and duplicate Content-Length.
From UniSpec/HttpSmuggleProof.lean and HttpSmuggle.lean. The model covers HTTP/1.1 framing on a keep-alive connection for the built-in JVM and Native servers. A parser outside the family (e.g. one comparing header names case-sensitively) is not covered.

---

# Lean proofs changed Uni's design

### :git-pull-request: Why Uni's Rx adopted the R3 event model
A theorem showed a recovered error could leave a stream **open forever**. One event model fixed both run modes.

=== col

### :layout-template: A DOM rendering bug, found and fixed in the model
The model showed one placement strategy broke **"everything renders at its anchor"**. The model now checks the fix.

=== row

A failed proof finds the design flaw **before users do**.{.takeaway}

=== notes
RxRecover.lean keeps the old default and continuous modes as a baseline; RxR3.lean proves default_mode_eq (default mode = the R3 model plus resumeAsFailure) and continuous_mode_eq. DomRender.lean models `appendThenMove` (before the fix) and `atAnchor` (the fix), and proves the clear walk removes exactly a section's content when markers are paired, and crashes when they are not, as before the fix.

---

# How CI keeps the proofs valid

- :shield-check: **Proof gate** No `sorry`, no extra axioms
- :hammer: **No warnings** `lake build --wfail` in CI
- :refresh-cw: **Weekly Lean bump** Every proof re-checked
- :bug: **Planted bugs** The oracle must catch them
{.grid}

=== notes
Check.lean is the proof gate: it fails the build if any UniSpec declaration depends on sorryAx, a native_decide axiom, or a declared axiom. Without it, `lake build` would only warn about an unfinished proof. The weekly lean-update workflow bumps lean-toolchain in a deps/lean-toolchain PR.

--- columns 2:3

# A Lean oracle lets fuzzing catch every planted bug

- **18 mutants** of real HTTP parser bugs
- **Fuzzing alone** caught 8
- **With the Lean model** as oracle: all 18
- **Fuzzing with the model** runs nightly

=== col

```chart {h=400}
type: bar
x: [Fuzzing alone, Fuzzing + Lean oracle]
series:
  Mutants caught (of 18): [8, 18]
highlight: Fuzzing + Lean oracle
labels: true
max: 18
```

=== notes
spec/lean/mutants/mutate_http_reader.py plants each bug in SocketHttpProtocol.scala, runs HttpReaderFuzzTest with a fixed seed, and restores the file. The oracle compares every mutated input against the lenient parsers of HttpSmuggle.lean, three RFC 9112 rules, and the model's own outcomes.

--- section {show}

# APIs for AI *agents*

---

# AI agents read, write, call, and operate Uni

- :file-text: **Readable docs** `llms.txt` and Markdown pages
- :puzzle: **Bundled skill** Compile-checked snippets
- :wrench: **MCP from a trait** Methods become tools
- :message-square: **Typed LLM APIs** Claude, OpenAI, Gemini
- :mouse-pointer-click: **UiAgent** Operate the UI, no screenshots
- :repeat: **One style** Code for one module reads like the rest
{.grid}

=== notes
Plugin: `/plugin marketplace add wvlet/uni` then `/plugin install uni@uni`. Docs are also indexed by Context7 and DeepWiki.

--- columns 3:2

# Call Claude, OpenAI, and Gemini from Scala with typed APIs

```scala reset
val claude = AnthropicClient(AnthropicConfig.fromEnv)

val request = MessagesRequest(
  model = "claude-sonnet-5-6",
  maxTokens = 1024,
  messages = Seq(Message.user("Name 3 build tools"))
)

// One Rx of the response, or an Rx of SSE events
val reply: Rx[MessagesResponse] = claude.messages(request)
val events: Rx[StreamEvent] = claude.stream(request)
```

=== col

| API {nowrap} | Hosts |
|---|---|
| **Anthropic** Messages | Anthropic, Vertex AI, Bedrock |
| **OpenAI** Responses, Chat | OpenAI, Bedrock, vLLM, Ollama |
| **Gemini** generateContent | AI Studio, Vertex AI |
{.small}

- **Exact vendor JSON** for each API
- **Converters** between vendors, streaming included
- **Traced**, prompts never recorded

=== notes
From docs/ai/index.md (package wvlet.uni.ai). Every client implements the vendor-neutral LlmClient (LlmRequest, LlmResponse, LlmStreamPart). Example from the docs: a Claude Code request served by an OpenAI model, with AnthropicConverter.StreamEncoder adding the framing Anthropic clients expect. Bedrock is reached through the vendors' own APIs on bedrock-runtime. A failed call ends the Rx with LlmApiException; the clients don't retry on their own, since a retried completion is billed twice — wrap with Retry where that is safe. Runs on the JVM, Scala.js, and Scala Native in the same `uni` artifact.

--- columns 3:2

# A Scala trait becomes an MCP server

```scala reset
case class Forecast(city: String, temp: Double, condition: String)

trait WeatherService:
  @description("Return the current weather forecast for a city")
  def forecast(
      @description("City name, e.g. Tokyo") city: String,
      @description("Temperature unit") unit: String = "celsius"
  ): Forecast

@main def start(): Unit = MCP.server
  .withName("weather")
  .withTools[WeatherService](WeatherServiceImpl())
  .serveStdio()
```

=== col

- **Input schemas** from the signature
- **Async tools** with `Rx[A]`
- **Ship anywhere**: JVM, Node.js, or a native binary

=== notes
Logs go to stderr, so stdout stays protocol-clean. Defaults and Option parameters are optional in the derived schema.

--- columns 3:2

# UiAgent lets an agent use the screen people use

```scala js reset
val form = div(
  Select(region, options = Seq("tokyo", "oregon"),
    optionLabel = name => name).withLabel("Region"),
  Button("Delete project")
    .danger(UiAgent.confirm("Delete the project?")),
  Input(apiKey).withLabel("API key")(UiAgent.secret)
)

val agent = UiAgent.install(AgentPolicy.allowAll)
agent.snapshot()   // refs, kinds, labels, actions
agent.act("select:region", "select", Some("oregon"))
```

=== col

- **Snapshots, not screenshots**
- **Policies** decide what agents may do
- **Humans confirm**; secrets stay redacted
- **Served** as MCP tools or WebMCP

=== notes
Policies: allowAll, readOnly, or a predicate. confirm waits for a person; secret redacts. Also served from an Electron app.
Agent changes go through the component's onChange with ChangeSource.Agent, so a handler can cancel them. Values are validated against each action's JSON Schema (a select lists its options as an enum).

--- section {show}

# Why Uni is *built this way*

---

# Design principles

- :server-cog: **Production practices as libraries** Retry, telemetry, and testing
- :trending-up: **Many small, measured gains** Such as Snappy decoding 22–30% faster
- :graduation-cap: **Learn from new language features** Scala 3 shapes the APIs
- :bot: **Written for AI agents** APIs, docs, and a bundled skill
{.grid}

=== notes
The four principles behind the deck's sections: control flow and telemetry are production practice turned into libraries; the Native server and Iceberg work are marginal gains stacked up, each measured before and after; Scala 3 features (inline defs, derives, enums, opaque types) are where the API design started over; and the docs, the uni skill, and MCP/UiAgent make agents first-class users.

--- columns 2:3

# Uni keeps what worked in Airframe and fixes what confused users

1. **2016** Airframe begins
2. **Scala 2 and 3** Cross-built
3. **2026** Uni: Scala 3 only
{.timeline}

Airframe is still maintained for Scala 2 projects.{.small .muted}

=== col

- **Design from Airframe**, in production since 2016
- **Dropped** features few people used
- **Clearer names**: `airframe-di` became `Design`
- **Scala 3 only**: no cross-version builds
- **Developer experience first**
- **Designed for AI agents**

=== notes
Uni is the Scala 3 successor of Airframe (docs/guide/index.md). Airframe supports Scala 2 and 3 and remains maintained, with no plan to deprecate it; for a new Scala 3 project, use Uni. Uni bundles the core utilities into a few modules (uni, uni-netty, uni-test) instead of many airframe-* artifacts. The Airframe migration table in "Uni for AI agents" maps the APIs.

---

# Takeaways

- :package: **One dependency, the whole stack** No version conflicts
- :globe: **One codebase** JVM, browser, native
- :gauge: **Fast and small** 94k req/s on the JVM; 27 MB as a native server
- :shield-check: **Tested to the spec** Unit, fuzz, and Lean proofs
- :bot: **Built for agents** MCP, UiAgent, LLM APIs
- :activity: **Production controls** Retry, fibers, telemetry
{.grid}

--- title

# Start with *one line*

`"org.wvlet.uni" %% "uni"`{.subtitle}

Docs and blog: **wvlet.org/uni**{.meta}

Code: **github.com/wvlet/uni**{.meta}

Agents: `/plugin install uni@uni`{.meta}

=== notes
Recap the arc: one library, every runtime, Rust-class native performance in a fraction of the memory, the data lake in pure Scala, tests down to Lean proofs, and agents as first-class users. Newer releases are on repo.wvlet.org; add the `"wvlet" at "https://repo.wvlet.org/maven2"` resolver. Thank the audience and take questions.
