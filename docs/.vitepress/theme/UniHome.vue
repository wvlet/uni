<script setup lang="ts">
import { useData, withBase } from 'vitepress'

const { theme } = useData()

// Excerpts of the "Example" fences in docs/index.md, which docSnippets compiles, and the output of
// running them; keep the two in sync by hand. The agent's wording is an example.
const apiCode = `case class Order(id: String, status: String)
  derives Weaver

trait OrderService:
  def track(id: String): Order`

const exposeCode = `// RPC over HTTP
Http.server
  .withRPCHandler(RPCRouter.of[OrderService](impl))

// Tools for AI agents
MCP.server.withTools[OrderService](impl)`

const keywords = new Set([
  'package', 'import', 'case', 'class', 'trait', 'object', 'def', 'val', 'var', 'extends', 'with', 'derives',
  'if', 'then', 'else', 'match', 'new', 'override', 'private', 'given', 'using', 'enum', 'for', 'yield', 'return'
])

function escapeHtml(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
}

/** A definition, a call with arguments or a block, or a UniTest assertion written as an operator. */
function isFunction(name: string, before: string, after: string): boolean {
  return /\bdef $/.test(before) || /^(\(|\[| \{)/.test(after) || /^should[A-Z]/.test(name)
}

/** A small Scala/sbt highlighter, run at build time, so the page needs no client-side highlighting. */
function highlight(code: string): string {
  const token = /(\/\/.*)|(s?"(?:[^"\\]|\\.)*")|(@\w+)|(%%?)|\b([A-Za-z_]\w*)\b|(\d+)/g
  let out = ''
  let last = 0
  for (const m of code.matchAll(token)) {
    out += escapeHtml(code.slice(last, m.index))
    const [text, comment, str, annotation, op, ident, num] = m
    const cls = comment
      ? 'tk-comment'
      : str
        ? 'tk-string'
        : annotation
          ? 'tk-annotation'
          : op
            ? 'tk-op'
            : num
              ? 'tk-number'
              : ident && keywords.has(ident)
                ? 'tk-keyword'
                : ident && /^[A-Z]/.test(ident)
                  ? 'tk-type'
                  : ident && isFunction(ident, code.slice(0, m.index), code.slice(m.index! + text.length))
                    ? 'tk-function'
                    : ''
    out += cls ? `<span class="${cls}">${escapeHtml(text)}</span>` : escapeHtml(text)
    last = m.index! + text.length
  }
  return out + escapeHtml(code.slice(last))
}

const apiHtml = highlight(apiCode)
const exposeHtml = highlight(exposeCode)

const tk = (cls: string, text: string) => `<span class="tk-${cls}">${escapeHtml(text)}</span>`

const apiResults = [
  {
    title: 'From Scala',
    badge: 'generated client',
    link: '/http/rpc#generating-a-client',
    html: highlight('orders.track("A-1024")\n// Order("A-1024", "Out for delivery")')
  },
  {
    title: 'Over HTTP',
    badge: 'RPC',
    link: '/http/rpc#serving-rpc',
    html: [
      tk('type', 'POST') + ' /shop.OrderService/track',
      tk('string', '{"id":"A-1024","status":"Out for delivery"}')
    ].join('\n')
  },
  {
    title: 'From an AI agent',
    badge: 'MCP · example',
    link: '/mcp/',
    html: [
      tk('prompt', '>') + ' Where is my order A-1024?',
      tk('string', '●') + ' ' + tk('function', 'track') + '(id: ' + tk('string', '"A-1024"') + ')',
      'It is out for delivery.'
    ].join('\n')
  }
]

const sbtHtml = highlight(`resolvers += "wvlet" at "https://repo.wvlet.org/maven2"

libraryDependencies += "org.wvlet.uni" %% "uni" % "${theme.value.uniVersion}"`)

const cliHtml = highlight(`//> using repository https://repo.wvlet.org/maven2
//> using dep org.wvlet.uni::uni:${theme.value.uniVersion}`)

const platforms = ['JVM', 'Node.js', 'Browser', 'Scala Native']

type Area = {
  name: string
  link: string
  /** Plain text with Markdown links, rendered by `linked` */
  description: string
  tags: { text: string; link: string; self?: boolean }[]
}

/** Renders `[text](/path)` as a link. */
function linked(text: string): string {
  return escapeHtml(text).replace(
    /\[([^\]]+)\]\(([^)]+)\)/g,
    (_, label, path) => `<a href="${withBase(path)}">${label}</a>`
  )
}

// The groups of the module index (docs/modules.md), with neighbors merged into nine cards.
// docs/index.md and docs/guide/index.md list the same groups. /modules lists every page.
const areas: Area[] = [
  {
    name: 'Core',
    link: '/core/',
    description:
      '[Object wiring](/core/design) with lifecycles, [logging](/core/logging) with source locations, [typed errors](/core/result), and [settings](/core/settings) that survive restarts.',
    tags: [
      { text: 'Design', link: '/core/design' },
      { text: 'Logging', link: '/core/logging' },
      { text: 'Surface', link: '/core/surface' },
      { text: 'Result', link: '/core/result' },
      { text: 'SettingStore', link: '/core/settings' },
      { text: 'Utilities', link: '/core/utilities' }
    ]
  },
  {
    name: 'Data & Files',
    link: '/text/',
    description:
      'Codecs from one [derives Weaver](/core/weaver), parsers for common [text formats](/text/), and cross-platform [file access](/core/filesystem) and [subprocesses](/core/io#subprocess-execution).',
    tags: [
      { text: 'Weaver', link: '/core/weaver' },
      { text: 'JSON', link: '/core/json' },
      { text: 'MessagePack', link: '/core/msgpack' },
      { text: 'YAML', link: '/text/yaml' },
      { text: 'Markdown', link: '/text/markdown' },
      { text: 'CSV', link: '/text/csv' },
      { text: 'Cron', link: '/text/cron' },
      { text: 'IO', link: '/core/io' },
      { text: 'FileSystem', link: '/core/filesystem' },
      { text: 'Canvas', link: '/core/canvas' }
    ]
  },
  {
    name: 'Rx & Control Flow',
    link: '/rx/',
    description:
      '[Reactive streams](/rx/basics) for async code and UI state, and [control flow](/control/) that keeps a service running: [retries](/control/retry), [caching](/control/cache), and [resource handling](/control/resource).',
    tags: [
      { text: 'Rx', link: '/rx/' },
      { text: 'Operators', link: '/rx/operators' },
      { text: 'Events', link: '/rx/events' },
      { text: 'Concurrency', link: '/rx/concurrency' },
      { text: 'Fiber', link: '/control/fiber' },
      { text: 'Retry', link: '/control/retry' },
      { text: 'Circuit breaker', link: '/control/circuit-breaker' },
      { text: 'Rate limiter', link: '/control/rate-limiter' },
      { text: 'Cache', link: '/control/cache' },
      { text: 'Resource', link: '/control/resource' },
      { text: 'Background task', link: '/control/background-task' }
    ]
  },
  {
    name: 'HTTP & RPC',
    link: '/http/',
    description:
      '[Sync and async clients](/http/client) with [retry](/http/retry), a [built-in server](/http/server) on every platform, and [RPC services](/http/rpc) defined as Scala traits, with [client generation](/http/rpc#generating-a-client) at build time.',
    tags: [
      { text: 'Client', link: '/http/client' },
      { text: 'Server', link: '/http/server' },
      { text: 'Router', link: '/http/router' },
      { text: 'RPC', link: '/http/rpc' },
      { text: 'OpenAPI', link: '/http/openapi' },
      { text: 'SSE', link: '/http/sse' },
      { text: 'WebSocket', link: '/http/websocket' },
      { text: 'Telemetry', link: '/http/telemetry' }
    ]
  },
  {
    name: 'Cloud Data',
    link: '/cloud/',
    description:
      'Read and write [Parquet](/cloud/parquet) files and [Iceberg](/cloud/iceberg) tables in [S3, GCS, and Azure Blob](/cloud/storage), and read [Delta Lake](/cloud/delta) tables, in pure Scala with no Hadoop or cloud SDKs.',
    tags: [
      { text: 'Object storage', link: '/cloud/storage' },
      { text: 'Parquet', link: '/cloud/parquet' },
      { text: 'Iceberg', link: '/cloud/iceberg' },
      { text: 'Delta Lake', link: '/cloud/delta' },
      { text: 'Arrow IPC', link: '/cloud/arrow' },
      { text: 'MPC1', link: '/cloud/plazma' }
    ]
  },
  {
    name: 'AI',
    link: '/ai/',
    description:
      'Typed [Anthropic, OpenAI, and Gemini APIs](/ai/) with converters between vendors, [MCP servers](/mcp/) built from a Scala trait, and [UIs that agents can operate](/dom/agents).',
    tags: [
      { text: 'LLM APIs', link: '/ai/' },
      { text: 'MCP servers', link: '/mcp/' },
      { text: 'UiAgent', link: '/dom/agents' }
    ]
  },
  {
    name: 'Web UI & CLI',
    link: '/dom/',
    description:
      '[Reactive web UIs](/dom/rxelement) and [ready-made components](/dom/ui) on Scala.js, [Electron desktop apps](/http/electron), and [terminal tools](/cli/) with [colors](/cli/tint), [progress bars](/cli/progress), and [line editing](/cli/line-reader).',
    tags: [
      { text: 'uni-dom', link: '/dom/rxelement' },
      { text: 'uni-ui', link: '/dom/ui' },
      { text: 'Gallery', link: '/gallery/index.html', self: true },
      { text: 'Theming', link: '/dom/theming' },
      { text: 'Electron', link: '/http/electron' },
      { text: 'CLI', link: '/cli/' },
      { text: 'Launcher', link: '/cli/launcher' }
    ]
  },
  {
    name: 'Testing',
    link: '/unitest/',
    description:
      '[UniTest](/unitest/), a test framework for the JVM, Scala.js, and Scala Native, with [fixtures](/unitest/fixtures), [async tests](/unitest/async), [property-based testing](/unitest/property), and [fuzzing](/unitest/fuzzing). Add it with [uni-test](/unitest/#_1-set-up).',
    tags: [
      { text: 'Quick Start', link: '/unitest/' },
      { text: 'Assertions', link: '/unitest/assertions' },
      { text: 'Organizing', link: '/unitest/organizing' },
      { text: 'Fixtures', link: '/unitest/fixtures' },
      { text: 'Async', link: '/unitest/async' },
      { text: 'Error paths', link: '/unitest/logs' },
      { text: 'Results', link: '/unitest/results' },
      { text: 'Property', link: '/unitest/property' },
      { text: 'Fuzzing', link: '/unitest/fuzzing' },
      { text: 'DOM', link: '/dom/testing' },
      { text: 'Running', link: '/unitest/running' }
    ]
  },
  {
    name: 'Build Tools',
    link: '/build/sbt-uni',
    description:
      'sbt plugins for [restarting your app](/build/sbt-uni#background-fork-run) on every code change, [browser tests](/build/sbt-uni-playwright), [cross-building](/build/sbt-uni-crossproject), and [small javadoc jars](/build/sbt-uni-javadoc).',
    tags: [
      { text: 'sbt-uni', link: '/build/sbt-uni' },
      { text: 'Playwright', link: '/build/sbt-uni-playwright' },
      { text: 'Cross-build', link: '/build/sbt-uni-crossproject' },
      { text: 'Javadoc', link: '/build/sbt-uni-javadoc' }
    ]
  }
]

const artifacts = [
  { name: 'uni', link: '/guide/installation', detail: 'Everything but tests and build tools', platforms: 'JVM · JS · Native' },
  { name: 'uni-test', link: '/unitest/', detail: 'UniTest framework', platforms: 'JVM · JS · Native' },
  { name: 'uni-netty', link: '/http/server#tuning-one-backend', detail: 'Optional Netty server backend', platforms: 'JVM' }
]

const steps = [
  {
    title: 'Minimal dependencies',
    body: 'On the JVM, <code>uni</code> depends only on the Scala 3 standard library. Scala.js and Scala Native add only the platform shims they need, such as <code>java.time</code>.'
  },
  {
    title: 'One version to upgrade',
    body: 'Object wiring, logging, codecs, HTTP, and tests are released together, so they never disagree on transitive dependencies.'
  },
  {
    title: 'One codebase on three platforms',
    body: 'The same code runs on the JVM, in Node.js or the browser, and as a Scala Native binary.'
  }
]

// From the Hello World section of docs/dom/index.md, which docSnippetsJS compiles
const uiHtml = highlight(`import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*

class Greeter extends RxElement:
  private val name = Rx.variable("")
  override def render: RxElement =
    div(
      Input(name).withLabel("Name").withPlaceholder("Your name"),
      p(name.map(n => s"Hello, \${if n.isEmpty then "World" else n}!"))
    )

Greeter().renderTo("app")`)

const uiPoints = [
  {
    title: 'uni-dom',
    link: '/dom/rxelement',
    body: 'Components are plain Scala classes with a type-checked HTML DSL. An Rx value in the markup re-renders only its part of the DOM, with no virtual DOM.'
  },
  {
    title: 'uni-ui',
    link: '/dom/ui',
    body: 'Ready-made, accessible components: buttons, inputs, tabs, overlays, virtualized lists, trees, tables, and a dock, styled by one CSS file with light and dark themes.'
  },
  {
    title: 'Desktop and agents',
    link: '/http/electron',
    body: 'The same code runs in an Electron app with typed RPC to the main process, and UiAgent lets an AI agent read and operate the screen.'
  }
]

// Each code is from the Quick Start (docs/unitest/index.md), which docSnippets compiles; keep the two
// in sync by hand.
const testPoints = [
  {
    title: 'Assertions',
    tab: 'Assert',
    link: '/unitest/assertions',
    body: 'Compare values with shouldBe and shouldMatch.',
    html: highlight(`import wvlet.uni.test.*

class CodeTest extends UniTest:
  test("encode an ID") {
    Code.encode(35) shouldBe "z"
    Code.encode(36) shouldBe "10"
  }

  test("reject an invalid code") {
    val e = intercept[NumberFormatException] {
      Code.decode("?")
    }
    e.getMessage shouldContain "?"
  }`)
  },
  {
    title: 'Fixtures',
    tab: 'Fixture',
    link: '/unitest/fixtures',
    body: 'Take resources as arguments, and UniTest closes them.',
    html: highlight(`import wvlet.uni.log.LogSupport
import wvlet.uni.test.*

// Cheap to open, so each test gets its own
class Connection(db: TestDatabase) extends LogSupport with AutoCloseable:
  info("open connection")
  def query(sql: String): Int = 1
  override def close(): Unit = info("close connection")

class DatabaseTest extends UniTest:
  addDesign(_.bindSingleton[TestDatabase])   // shared by the suite
  addTestDesign(_.bindSingleton[Connection]) // new for each test

  test("query") { (conn: Connection) =>
    conn.query("select 1") shouldBe 1
  }`)
  },
  {
    title: 'Async tests',
    tab: 'Async',
    link: '/unitest/async',
    body: 'Return an Rx or a Future. The HTTP client here is from uni.',
    html: highlight(`import wvlet.uni.http.{Http, HttpAsyncClient, Request}
import wvlet.uni.test.*

class HttpClientTest extends UniTest:
  addDesign(
    _.bindSingleton[TestServer]
      .bindProvider[TestServer, HttpAsyncClient](server =>
        Http.client.withBaseUri(server.uri).newAsyncClient
      )
  )

  test("send a request") { (client: HttpAsyncClient) =>
    client.send(Request.get("/hello/Ann")).map { response =>
      response.contentAsString shouldBe Some("Hello, Ann!")
    }
  }`)
  },
  {
    title: 'Property-based testing',
    tab: 'Property',
    link: '/unitest/property',
    body: 'Write a rule, and forAll makes up the inputs.',
    html: highlight(`import wvlet.uni.test.*

class LargestTest extends UniTest:
  // UniTest chooses the inputs, and you write a rule that always holds
  test("the largest number is in the list") {
    forAll { (numbers: List[Int]) =>
      if numbers.nonEmpty then
        numbers shouldContain largest(numbers)
    }
  }`)
  },
  {
    title: 'Fuzzing',
    tab: 'Fuzz',
    link: '/unitest/fuzzing',
    body: 'Give a sample, and UniTest looks for inputs that crash.',
    html: highlight(`import wvlet.uni.test.*

class ParsePortTest extends UniTest:
  test("read the port") {
    parsePort("localhost:8080") shouldBe Some(8080)
    parsePort("localhost") shouldBe None
  }

  test("never throw on any text") {
    fuzzString("parse-port").withSeeds("localhost:8080") { text =>
      parsePort(text)
    }
  }`)
  }
]

const testSbtHtml = highlight(`resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
libraryDependencies += "org.wvlet.uni" %% "uni-test" % "${theme.value.uniVersion}" % Test
testFrameworks += new TestFramework("wvlet.uni.test.Framework")`)

const agentDocs = [
  { name: 'llms.txt', detail: 'Page index', href: 'https://wvlet.org/uni/llms.txt' },
  { name: 'llms-full.txt', detail: 'All docs in one file', href: 'https://wvlet.org/uni/llms-full.txt' },
  { name: 'Context7', detail: 'context7.com/wvlet/uni', href: 'https://context7.com/wvlet/uni' }
]

const agentHtml = [
  '<span class="tk-comment"># Add the uni skill to Claude Code</span>',
  '<span class="tk-prompt">&gt;</span> /plugin marketplace add wvlet/uni',
  '<span class="tk-prompt">&gt;</span> /plugin install uni@uni'
].join('\n')
</script>

<template>
  <div class="uni-home">
    <header class="uh-hero">
      <div class="uh-aurora" aria-hidden="true"><span /><span /><span /></div>
      <div class="uh-hero-text">
        <div class="uh-brand">
          <img :src="withBase('/uni-logo.svg')" alt="" width="64" height="64" />
          <span>Uni</span>
        </div>
        <p class="uh-eyebrow">
          <span class="uh-dot" />
          Open source · Apache 2.0 ·
          <a :href="withBase('/guide/for-ai-agents')">Built for AI agents too</a>
        </p>
        <h1 class="uh-title">
          One Scala 3 library<br />
          <em class="uh-shimmer">for the whole stack</em>
        </h1>
        <p class="uh-lede">
          Object wiring, logging, JSON and MessagePack, HTTP and RPC, Parquet and Iceberg on
          object storage, LLM APIs, MCP servers, web UI, and testing, from one dependency with
          minimal transitive ones. The same code runs on the JVM, in Node.js and the browser, and
          as a Scala Native binary.
        </p>
        <div class="uh-ctas">
          <a class="uh-btn uh-btn-solid" :href="withBase('/guide/')">Get started →</a>
          <a class="uh-btn uh-btn-ghost" :href="withBase('/gallery/index.html')" target="_self">UI Gallery</a>
          <a class="uh-btn uh-btn-ghost" :href="withBase('/modules')">Browse modules</a>
          <a class="uh-btn uh-btn-ghost" href="https://github.com/wvlet/uni">GitHub</a>
        </div>
        <p class="uh-coming">
          Coming from <a :href="withBase('/guide/for-ai-agents#how-do-i-migrate-from-airframe')">Airframe</a>
          or using the <a :href="withBase('/guide/uni-vs-scala-toolkit')">Scala Toolkit</a>?
        </p>
      </div>

      <div class="uh-hero-visual">
        <div class="uh-glow" aria-hidden="true" />
        <div class="uh-window uh-output">
          <input id="uh-tab-sbt" type="radio" name="uh-tab" aria-label="build.sbt" checked />
          <input id="uh-tab-cli" type="radio" name="uh-tab" aria-label="Scala CLI" />
          <div class="uh-bar">
            <i /><i /><i />
            <div class="uh-tabs">
              <label for="uh-tab-sbt" class="uh-t-sbt">build.sbt</label>
              <label for="uh-tab-cli" class="uh-t-cli">Scala CLI</label>
            </div>
          </div>
          <div class="uh-panels">
            <pre class="uh-code uh-p-sbt"><code v-html="sbtHtml" /></pre>
            <pre class="uh-code uh-p-cli"><code v-html="cliHtml" /></pre>
          </div>
        </div>
      </div>
    </header>

    <section class="uh-strip" aria-label="Where Uni runs">
      <div class="uh-strip-group">
        <span class="uh-kicker">Runs on</span>
        <ul>
          <li v-for="p in platforms" :key="p">{{ p }}</li>
        </ul>
      </div>
    </section>

    <section class="uh-why">
      <div class="uh-section-head">
        <p class="uh-kicker">Why one library</p>
        <h2>Many libraries, <em class="uh-shimmer">or one Uni</em></h2>
        <p>
          A Scala 3 service needs object wiring, logging, codecs, HTTP, and tests, and usually a
          library for each. Uni ships them together, with one style for you and your AI agent.
        </p>
        <ol class="uh-steps">
          <li v-for="(s, i) in steps" :key="s.title">
            <b>{{ String(i + 1).padStart(2, '0') }}</b>
            <div>
              <h3>{{ s.title }}</h3>
              <p v-html="s.body" />
            </div>
          </li>
        </ol>
        <p class="uh-note">
          Focused libraries and ecosystems such as sttp, circe, ZIO, and MacWire are good choices,
          and Uni works alongside them. Uni fits best when you want these pieces from one place,
          especially when targeting Scala.js or Scala Native.
        </p>
        <p class="uh-readmore">
          <a :href="withBase('/blog/introducing-uni')">Read: Introducing Uni →</a>
        </p>
      </div>
      <figure class="uh-why-visual">
        <div class="uh-window">
          <img
            :src="withBase('/blog/many-libraries-or-one-uni.webp')"
            alt="Many libraries, or one Uni? A tangled tower of separate libraries next to a unicorn carrying all of them in one bag."
            loading="lazy"
          />
        </div>
        <figcaption>
          <a href="https://github.com/wvlet/wvlet">Wvlet</a>, a flow-style query language with its
          own CLI and server, is built on <code>uni</code>, <code>uni-test</code>, and
          <code>uni-netty</code>.
        </figcaption>
      </figure>
    </section>

    <section class="uh-ui">
      <div class="uh-ui-head">
        <p class="uh-kicker">RPC · MCP</p>
        <h2>Your Scala trait <em class="uh-shimmer">is the API</em></h2>
        <p>Call it from Scala, over HTTP, or from an AI agent. No routes and no schemas to write.</p>
      </div>
      <div class="uh-ui-body uh-api">
        <div class="uh-ui-visual">
          <div class="uh-window">
            <div class="uh-bar">
              <i /><i /><i />
              <span class="uh-bar-title">OrderService.scala</span>
              <span class="uh-badge">your API</span>
            </div>
            <pre class="uh-code"><code v-html="apiHtml" /></pre>
          </div>
          <div class="uh-window">
            <div class="uh-bar">
              <i /><i /><i />
              <span class="uh-bar-title">Serve it</span>
              <span class="uh-badge">RPC and MCP</span>
            </div>
            <pre class="uh-code"><code v-html="exposeHtml" /></pre>
          </div>
        </div>
        <ul class="uh-api-results">
          <li v-for="r in apiResults" :key="r.title">
            <div class="uh-window">
              <div class="uh-bar">
                <a class="uh-bar-title" :href="withBase(r.link)">{{ r.title }}</a>
                <span class="uh-badge">{{ r.badge }}</span>
              </div>
              <pre class="uh-code"><code v-html="r.html" /></pre>
            </div>
          </li>
        </ul>
      </div>
    </section>

    <section class="uh-ui">
      <div class="uh-ui-head">
        <p class="uh-kicker">Web UI · Scala.js</p>
        <h2>Reactive UIs in Scala, <em class="uh-shimmer">with the components ready</em></h2>
        <p>
          Build browser and desktop UIs with the same Rx, codecs, and RPC as your server. Every
          component runs live next to its code in the gallery, so you can try it before you write
          a line.
        </p>
      </div>
      <div class="uh-ui-body uh-ui-row">
        <div class="uh-ui-text">
          <ol class="uh-steps">
            <li v-for="u in uiPoints.slice(0, 1)" :key="u.title">
              <b>→</b>
              <div>
                <h3><a :href="withBase(u.link)">{{ u.title }}</a></h3>
                <p>{{ u.body }}</p>
              </div>
            </li>
          </ol>
        </div>
        <div class="uh-ui-visual">
          <div class="uh-window">
            <div class="uh-bar">
              <i /><i /><i />
              <span class="uh-bar-title">Greeter.scala</span>
              <span class="uh-badge">scala.js</span>
            </div>
            <pre class="uh-code"><code v-html="uiHtml" /></pre>
          </div>
        </div>
      </div>
      <div class="uh-ui-body uh-ui-row">
        <div class="uh-ui-text">
          <ol class="uh-steps">
            <li v-for="u in uiPoints.slice(1)" :key="u.title">
              <b>→</b>
              <div>
                <h3><a :href="withBase(u.link)">{{ u.title }}</a></h3>
                <p>{{ u.body }}</p>
              </div>
            </li>
          </ol>
          <div class="uh-ctas">
            <a class="uh-btn uh-btn-solid" :href="withBase('/gallery/index.html')" target="_self">Open the UI gallery →</a>
            <a class="uh-btn uh-btn-ghost" :href="withBase('/dom/')">Web UI docs</a>
          </div>
        </div>
        <div class="uh-ui-visual">
          <a class="uh-window uh-ui-shot" :href="withBase('/gallery/index.html')" target="_self">
            <img
              :src="withBase('/uni-gallery-1280x640.png')"
              alt="The Uni UI Gallery: a Button story with its live preview next to its Scala source"
              loading="lazy"
            />
          </a>
        </div>
      </div>
    </section>

    <section class="uh-ui">
      <div class="uh-ui-head">
        <p class="uh-kicker">UniTest · Testing</p>
        <h2>From the first assertion <em class="uh-shimmer">to fuzzing</em></h2>
        <p>
          One test dependency, and the same tests run on the JVM, Scala.js, and Scala Native.
        </p>
      </div>
      <div class="uh-ui-body">
        <div class="uh-ui-text">
          <ol class="uh-steps">
            <li v-for="t in testPoints" :key="t.title">
              <b>→</b>
              <div>
                <h3><a :href="withBase(t.link)">{{ t.title }}</a></h3>
                <p>{{ t.body }}</p>
              </div>
            </li>
          </ol>
          <div class="uh-ctas">
            <a class="uh-btn uh-btn-solid" :href="withBase('/unitest/')">UniTest Quick Start →</a>
            <a class="uh-btn uh-btn-ghost" :href="withBase('/unitest/#assertion-cheat-sheet')">Cheat sheet</a>
          </div>
        </div>
        <div class="uh-ui-visual">
          <div class="uh-window uh-test-code">
            <input v-for="(t, i) in testPoints" :id="`uh-test-${i}`" :key="t.tab" type="radio" name="uh-test" :aria-label="t.title" :checked="i === 0" />
            <div class="uh-bar">
              <i /><i /><i />
              <div class="uh-tabs">
                <label v-for="(t, i) in testPoints" :key="t.tab" :for="`uh-test-${i}`">{{ t.tab }}</label>
              </div>
            </div>
            <div class="uh-test-panels">
              <pre v-for="t in testPoints" :key="t.tab" class="uh-code"><code v-html="t.html" /></pre>
            </div>
          </div>
          <div class="uh-window">
            <div class="uh-bar">
              <i /><i /><i />
              <span class="uh-bar-title">build.sbt</span>
              <span class="uh-badge">sbt</span>
            </div>
            <pre class="uh-code"><code v-html="testSbtHtml" /></pre>
          </div>
        </div>
      </div>
    </section>

    <section class="uh-areas">
      <div class="uh-areas-head">
        <p class="uh-kicker">What's inside</p>
        <h2>Everything an app needs, <em class="uh-shimmer">in one dependency</em></h2>
        <p>
          Add <code>"org.wvlet.uni" %% "uni"</code> and the app modules below are available.
          Testing and Build Tools are added on their own. Every name links to its page, and
          <a :href="withBase('/modules')">All Modules</a> lists them in one place.
        </p>
      </div>
      <div class="uh-grid">
        <article v-for="a in areas" :key="a.name" class="uh-card">
          <h3><a :href="withBase(a.link)">{{ a.name }}</a></h3>
          <p v-html="linked(a.description)" />
          <ul class="uh-tags">
            <li v-for="t in a.tags" :key="t.text">
              <a :href="withBase(t.link)" :target="t.self ? '_self' : undefined">{{ t.text }}</a>
            </li>
          </ul>
        </article>
      </div>
      <div class="uh-artifacts">
        <span class="uh-kicker">Artifacts</span>
        <ul>
          <li v-for="a in artifacts" :key="a.name">
            <a :href="withBase(a.link)"><code>{{ a.name }}</code></a>
            <span>{{ a.detail }}</span>
            <small>{{ a.platforms }}</small>
          </li>
        </ul>
      </div>
    </section>

    <section class="uh-agents">
      <div class="uh-agents-text">
        <p class="uh-kicker">For AI agents</p>
        <h3>Docs your coding agent can read</h3>
        <p>
          Every page is also published as Markdown. Agents get canonical imports, an Airframe
          migration table, and a list of common mistakes from
          <a :href="withBase('/guide/for-ai-agents')">Uni for AI Agents</a>, and Claude Code can
          install it as a skill.
        </p>
        <ul class="uh-list">
          <li v-for="d in agentDocs" :key="d.name">
            <a :href="d.href"><b>{{ d.name }}</b></a>
            <span>{{ d.detail }}</span>
          </li>
        </ul>
      </div>
      <div class="uh-window">
        <div class="uh-bar">
          <i /><i /><i />
          <span class="uh-bar-title">claude</span>
        </div>
        <pre class="uh-code"><code v-html="agentHtml" /></pre>
      </div>
    </section>

    <section class="uh-closing">
      <div class="uh-closing-panel">
        <img :src="withBase('/uni-logo.svg')" alt="" width="80" height="80" />
        <h2>Build your whole stack <em class="uh-shimmer">in Scala 3</em></h2>
        <div class="uh-ctas">
          <a class="uh-btn uh-btn-solid uh-btn-lg" :href="withBase('/guide/installation')">Install Uni</a>
          <a class="uh-btn uh-btn-ghost uh-btn-lg" :href="withBase('/book/')">Read the Uni Book</a>
          <a class="uh-btn uh-btn-ghost uh-btn-lg" :href="withBase('/gallery/index.html')" target="_self">Open the UI gallery</a>
        </div>
      </div>
    </section>
  </div>
</template>

<style>
.uni-home {
  --uh-bg: var(--vp-c-bg);
  --uh-bg-2: var(--vp-c-bg-soft);
  --uh-card: var(--vp-c-bg);
  --uh-ink: var(--vp-c-text-1);
  --uh-ink-2: var(--vp-c-text-2);
  --uh-line: var(--vp-c-divider);
  --uh-primary: var(--vp-c-brand-1);
  --uh-glow-1: hsl(186 90% 52% / 0.22);
  --uh-glow-2: hsl(192 75% 45% / 0.12);
  --uh-glow-3: hsl(198 90% 60% / 0.12);
  --uh-grid: hsl(190 30% 20% / 0.055);
  --uh-shine-1: 192 92% 22%;
  --uh-shine-2: 186 100% 38%;
  --uh-shine-3: 198 70% 34%;
  --uh-term: #0f1c20;
  --uh-radius: 18px;
  --uh-shadow: 0 30px 80px -30px hsl(196 60% 15% / 0.35), 0 8px 24px -12px hsl(196 60% 15% / 0.2);
  --uh-mono: var(--vp-font-family-mono);

  color: var(--uh-ink);
  background: var(--uh-bg);
  overflow-x: clip;
}

.dark .uni-home {
  --uh-card: var(--vp-c-bg-soft);
  --uh-bg-2: var(--vp-c-bg-alt);
  --uh-glow-1: hsl(186 100% 46% / 0.2);
  --uh-glow-2: hsl(186 92% 24% / 0.4);
  --uh-glow-3: hsl(186 100% 62% / 0.09);
  --uh-grid: hsl(186 100% 70% / 0.05);
  --uh-shine-1: 186 100% 46%;
  --uh-shine-2: 186 100% 74%;
  --uh-shine-3: 186 92% 40%;
  --uh-term: #071215;
  --uh-shadow: 0 30px 80px -30px #000000b3, 0 8px 24px -12px #00000080;
}

.uni-home h1,
.uni-home h2,
.uni-home h3 {
  margin: 0;
  border: 0;
  padding: 0;
  font-weight: 700;
  letter-spacing: -0.03em;
  line-height: 1.08;
  color: var(--uh-ink);
}

.uni-home em {
  font-style: normal;
}

.uni-home a {
  color: var(--uh-ink);
  text-decoration: underline;
  text-decoration-color: color-mix(in srgb, var(--uh-primary) 45%, transparent);
  text-underline-offset: 3px;
}

.uni-home a:hover {
  text-decoration-color: var(--uh-primary);
}

.uni-home p code,
.uni-home li code,
.uni-home figcaption code {
  padding: 1px 6px;
  border-radius: 4px;
  background: color-mix(in srgb, var(--uh-primary) 12%, transparent);
  font-family: var(--uh-mono);
  font-size: 0.86em;
}

.uh-kicker {
  margin: 0 0 16px;
  color: var(--uh-primary);
  font: 500 13px var(--uh-mono);
  letter-spacing: 0.12em;
  text-transform: uppercase;
}

.uh-shimmer {
  background: linear-gradient(
    100deg,
    hsl(var(--uh-shine-1)),
    hsl(var(--uh-shine-2)) 25%,
    hsl(var(--uh-shine-3)) 50%,
    hsl(var(--uh-shine-2)) 75%,
    hsl(var(--uh-shine-1))
  );
  background-size: 200% 100%;
  -webkit-background-clip: text;
  background-clip: text;
  color: transparent;
  animation: uh-shimmer 8s linear infinite;
}

@keyframes uh-shimmer {
  to { background-position: -200% 0; }
}

/* ---------- Buttons ---------- */

.uh-ctas {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.uni-home .uh-btn {
  display: inline-flex;
  align-items: center;
  padding: 12px 22px;
  border: 1px solid transparent;
  border-radius: 999px;
  font-size: 15px;
  font-weight: 600;
  line-height: 1;
  white-space: nowrap;
  text-decoration: none;
  transition: transform 0.2s, box-shadow 0.2s;
}

.uni-home .uh-btn:hover { transform: translateY(-1px); }
.uni-home .uh-btn:focus-visible { outline: 2px solid var(--uh-primary); outline-offset: 3px; }

.uni-home .uh-btn-solid {
  background: var(--uh-ink);
  color: var(--uh-bg);
  box-shadow: 0 10px 30px -12px color-mix(in srgb, var(--uh-ink) 60%, transparent);
}

.uni-home .uh-btn-ghost {
  border-color: var(--uh-line);
  background: color-mix(in srgb, var(--uh-card) 60%, transparent);
  backdrop-filter: blur(8px);
  color: var(--uh-ink);
}

.uni-home .uh-btn-lg { padding: 16px 28px; font-size: 16px; }

/* ---------- Hero ---------- */

.uh-hero {
  position: relative;
  isolation: isolate;
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.05fr);
  align-items: center;
  gap: 48px;
  max-width: 1320px;
  margin: 0 auto;
  padding: 64px clamp(16px, 5vw, 72px) 96px;
}

.uh-aurora {
  position: absolute;
  inset: 0 -10%;
  z-index: -1;
  overflow: hidden;
  pointer-events: none;
}

/* Hairline grid, faded toward the edges so it reads as texture */
.uh-aurora::before {
  content: '';
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(to right, var(--uh-grid) 1px, transparent 1px),
    linear-gradient(to bottom, var(--uh-grid) 1px, transparent 1px);
  background-size: 56px 56px;
  mask-image: radial-gradient(ellipse 60% 70% at 60% 30%, #000 20%, transparent 75%);
  -webkit-mask-image: radial-gradient(ellipse 60% 70% at 60% 30%, #000 20%, transparent 75%);
}

.uh-aurora::after {
  content: '';
  position: absolute;
  inset: 0;
  background: linear-gradient(to bottom, transparent 70%, var(--uh-bg));
}

.uh-aurora span {
  position: absolute;
  border-radius: 50%;
  animation: uh-drift 30s ease-in-out infinite alternate;
}

.uh-aurora span:nth-child(1) {
  width: 62vmax;
  height: 50vmax;
  top: -14%;
  right: 2%;
  background: radial-gradient(closest-side, var(--uh-glow-1), transparent);
}

.uh-aurora span:nth-child(2) {
  width: 48vmax;
  height: 40vmax;
  bottom: -20%;
  left: 0;
  background: radial-gradient(closest-side, var(--uh-glow-2), transparent);
  animation-delay: -10s;
}

.uh-aurora span:nth-child(3) {
  width: 30vmax;
  height: 24vmax;
  top: -12%;
  left: 18%;
  background: radial-gradient(closest-side, var(--uh-glow-3), transparent);
  animation-delay: -20s;
}

@keyframes uh-drift {
  to { transform: translate(3vmax, -2vmax) scale(1.06); }
}

.uh-brand {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-bottom: 24px;
  font-size: 36px;
  font-weight: 700;
  letter-spacing: -0.03em;
}

.uh-brand img {
  filter: drop-shadow(0 14px 24px hsl(190 80% 30% / 0.3));
}

.uh-eyebrow {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin: 0 0 24px;
  padding: 7px 14px;
  border: 1px solid var(--uh-line);
  border-radius: 999px;
  background: color-mix(in srgb, var(--uh-card) 60%, transparent);
  backdrop-filter: blur(8px);
  color: var(--uh-ink-2);
  font-size: 13px;
  font-weight: 500;
}

.uni-home .uh-eyebrow a { font-weight: 600; }

.uh-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: hsl(var(--uh-shine-2));
  box-shadow: 0 0 0 4px hsl(var(--uh-shine-2) / 0.22);
}

.uni-home .uh-title {
  font-size: clamp(38px, 4.4vw, 60px);
  letter-spacing: -0.04em;
}

.uh-title em { display: inline-block; }

.uh-section-head h2 em,
.uh-areas-head h2 em { white-space: nowrap; }

.uh-lede {
  max-width: 34em;
  margin: 24px 0 32px;
  color: var(--uh-ink-2);
  font-size: clamp(16px, 1.3vw, 18px);
  line-height: 1.65;
}

.uh-coming {
  margin: 20px 0 0;
  color: var(--uh-ink-2);
  font-size: 14px;
}

.uh-hero-visual {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.uh-glow {
  position: absolute;
  top: 50%;
  left: 50%;
  z-index: -1;
  width: 80%;
  aspect-ratio: 1;
  translate: -50% -50%;
  border-radius: 50%;
  background: radial-gradient(closest-side, var(--uh-glow-1), transparent);
}

/* ---------- Window frame ---------- */

.uh-window {
  overflow: hidden;
  border: 1px solid var(--uh-line);
  border-radius: var(--uh-radius);
  background: var(--uh-term);
  box-shadow: var(--uh-shadow);
}

.uh-window img {
  display: block;
  width: 100%;
}

.uh-bar {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 11px 14px;
  border-bottom: 1px solid hsl(0 0% 100% / 0.07);
  background: hsl(0 0% 100% / 0.03);
}

.uh-bar i {
  width: 11px;
  height: 11px;
  border-radius: 50%;
  background: hsl(0 0% 100% / 0.16);
}

.uh-bar-title {
  margin-left: 8px;
  color: hsl(190 15% 75%);
  font: 500 12px var(--uh-mono);
}

.uh-badge {
  margin-left: auto;
  padding: 3px 10px;
  border-radius: 999px;
  background: hsl(186 100% 42% / 0.16);
  color: hsl(186 85% 66%);
  font: 500 11px var(--uh-mono);
}

.uni-home .uh-code {
  margin: 0;
  padding: 16px 18px;
  overflow-x: auto;
  /* Long code lines still scroll, but without a scrollbar under each window */
  scrollbar-width: none;
  background: transparent;
  color: hsl(190 14% 72%);
  font: 13px/1.65 var(--uh-mono);
  white-space: pre;
}

.uni-home .uh-code::-webkit-scrollbar { display: none; }

.uni-home .uh-code code {
  padding: 0;
  background: none;
  font: inherit;
  color: inherit;
}

.uh-code .tk-keyword { color: #5ccfe6; }
.uh-code .tk-type { color: #ffcb6b; }
.uh-code .tk-function { color: #fff; }
.uh-code .tk-string { color: #c3e88d; }
.uh-code .tk-annotation { color: #c792ea; }
.uh-code .tk-number { color: #f78c6c; }
.uh-code .tk-op { color: #89ddff; }
.uh-code .tk-comment { color: #7c889b; }
.uh-code .tk-prompt { color: #5ccfe6; }
.uh-code .tk-level { color: #5ccfe6; }

/* Tabs are CSS-only radio inputs, so the page needs no client state */
.uh-output > input,
.uh-test-code > input {
  position: absolute;
  opacity: 0;
  pointer-events: none;
}

.uh-tabs {
  display: flex;
  gap: 4px;
  margin-left: 8px;
}

.uh-tabs label {
  padding: 3px 10px;
  border-radius: 6px;
  color: hsl(190 15% 62%);
  font: 500 12px var(--uh-mono);
  white-space: nowrap;
  cursor: pointer;
}

.uh-tabs label:hover { color: hsl(190 20% 85%); }

#uh-tab-sbt:checked ~ .uh-bar .uh-t-sbt,
#uh-tab-cli:checked ~ .uh-bar .uh-t-cli {
  background: hsl(0 0% 100% / 0.08);
  color: hsl(190 25% 92%);
}

#uh-tab-sbt:focus-visible ~ .uh-bar .uh-t-sbt,
#uh-tab-cli:focus-visible ~ .uh-bar .uh-t-cli {
  outline: 2px solid hsl(186 85% 60%);
  outline-offset: 1px;
}

/* Same height for every tab, so switching does not shift the layout */
.uh-panels { min-height: 84px; }

/* Wrap long dependency lines instead of hiding their ends */
.uni-home .uh-panels .uh-code { white-space: pre-wrap; }

.uh-p-cli,
#uh-tab-cli:checked ~ .uh-panels .uh-p-sbt {
  display: none;
}

#uh-tab-cli:checked ~ .uh-panels .uh-p-cli {
  display: block;
}

/* ---------- Platform strip ---------- */

.uh-strip {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 14px 28px;
  max-width: 1320px;
  margin: 0 auto;
  padding: 28px clamp(16px, 5vw, 72px);
  border-top: 1px solid var(--uh-line);
  border-bottom: 1px solid var(--uh-line);
}

.uh-strip-group {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 12px 24px;
}

.uh-strip .uh-kicker { margin: 0; }

.uh-strip ul {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 10px 32px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.uh-strip li {
  color: var(--uh-ink-2);
  font-size: 20px;
  font-weight: 600;
  letter-spacing: -0.02em;
}

/* ---------- Why ---------- */

.uh-why {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  align-items: center;
  gap: 56px;
  max-width: 1320px;
  margin: 0 auto;
  padding: 112px clamp(16px, 5vw, 72px) 72px;
}

.uni-home .uh-section-head h2,
.uni-home .uh-areas-head h2 {
  font-size: clamp(34px, 4vw, 54px);
}

.uh-section-head h2 + p,
.uh-areas-head h2 + p {
  max-width: 38em;
  margin: 22px 0 0;
  color: var(--uh-ink-2);
  font-size: 18px;
  line-height: 1.6;
}

.uh-steps {
  display: grid;
  gap: 20px;
  margin: 32px 0 0;
  padding: 0;
  list-style: none;
}

.uh-steps li {
  display: flex;
  gap: 18px;
}

.uh-steps b {
  color: var(--uh-primary);
  font: 500 13px/1.9 var(--uh-mono);
}

.uni-home .uh-steps h3 {
  font-size: 19px;
  letter-spacing: -0.02em;
}

.uh-steps p {
  margin: 6px 0 0;
  color: var(--uh-ink-2);
  line-height: 1.6;
}

.uh-note {
  margin: 28px 0 0;
  padding-left: 16px;
  border-left: 3px solid hsl(var(--uh-shine-2));
  color: var(--uh-ink-2);
  font-size: 15px;
  line-height: 1.6;
}

.uh-readmore {
  margin: 24px 0 0;
  font-weight: 600;
}

.uh-why-visual {
  margin: 0;
}

.uh-why-visual figcaption {
  margin-top: 18px;
  color: var(--uh-ink-2);
  font-size: 15px;
  line-height: 1.6;
}

/* ---------- Web UI ---------- */

.uh-ui {
  max-width: 1320px;
  margin: 0 auto;
  padding: 40px clamp(16px, 5vw, 72px) 96px;
}

.uni-home .uh-ui-head h2 { font-size: clamp(34px, 4vw, 54px); }
.uh-ui-head h2 em { white-space: nowrap; }

.uh-ui-head h2 + p {
  max-width: 40em;
  margin: 22px 0 0;
  color: var(--uh-ink-2);
  font-size: 18px;
  line-height: 1.6;
}

.uh-ui-body {
  display: grid;
  grid-template-columns: minmax(0, 0.9fr) minmax(0, 1.1fr);
  gap: 48px;
  margin-top: 40px;
}

.uh-ui-row { align-items: center; }

.uh-api {
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 88px;
  align-items: center;
}

.uh-api-results {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 20px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.uh-api-results li { position: relative; }
.uni-home .uh-api-results .uh-bar-title { margin: 0; color: hsl(190 25% 92%); }

/* A line from the trait to each result; the three light up in turn */
.uh-api-results li::before {
  content: '';
  position: absolute;
  top: 50%;
  right: calc(100% + 10px);
  width: 68px;
  height: 2px;
  border-radius: 2px;
  background: linear-gradient(to right, transparent, hsl(var(--uh-shine-2)));
  animation: uh-api-pulse 4.5s ease-in-out infinite;
}

.uh-api-results li:nth-child(2)::before { animation-delay: 1.5s; }
.uh-api-results li:nth-child(3)::before { animation-delay: 3s; }

@keyframes uh-api-pulse {
  0%, 40%, 100% { opacity: 0.3; }
  15% { opacity: 1; }
}

.uh-ui-text .uh-steps { margin-top: 0; }
.uni-home .uh-ui-text h3 a { text-decoration: none; }
.uh-ui-text .uh-ctas { margin-top: 32px; }

.uh-ui-visual {
  display: flex;
  flex-direction: column;
  gap: 24px;
}

.uh-ui-shot {
  display: block;
  transition: transform 0.25s;
}

.uh-ui-shot:hover { transform: translateY(-3px); }

/* One input, tab, and panel per test kind, in the same order. The panels share one grid cell, so
   the window keeps the height of the tallest one. */
.uh-test-panels { display: grid; }

.uh-test-panels > .uh-code {
  grid-area: 1 / 1;
  min-width: 0;
  visibility: hidden;
}

.uh-test-code > input:nth-of-type(1):checked ~ .uh-test-panels > :nth-child(1),
.uh-test-code > input:nth-of-type(2):checked ~ .uh-test-panels > :nth-child(2),
.uh-test-code > input:nth-of-type(3):checked ~ .uh-test-panels > :nth-child(3),
.uh-test-code > input:nth-of-type(4):checked ~ .uh-test-panels > :nth-child(4),
.uh-test-code > input:nth-of-type(5):checked ~ .uh-test-panels > :nth-child(5) {
  visibility: visible;
}

.uh-test-code > input:nth-of-type(1):checked ~ .uh-bar label:nth-child(1),
.uh-test-code > input:nth-of-type(2):checked ~ .uh-bar label:nth-child(2),
.uh-test-code > input:nth-of-type(3):checked ~ .uh-bar label:nth-child(3),
.uh-test-code > input:nth-of-type(4):checked ~ .uh-bar label:nth-child(4),
.uh-test-code > input:nth-of-type(5):checked ~ .uh-bar label:nth-child(5) {
  background: hsl(0 0% 100% / 0.08);
  color: hsl(190 25% 92%);
}

.uh-test-code > input:nth-of-type(1):focus-visible ~ .uh-bar label:nth-child(1),
.uh-test-code > input:nth-of-type(2):focus-visible ~ .uh-bar label:nth-child(2),
.uh-test-code > input:nth-of-type(3):focus-visible ~ .uh-bar label:nth-child(3),
.uh-test-code > input:nth-of-type(4):focus-visible ~ .uh-bar label:nth-child(4),
.uh-test-code > input:nth-of-type(5):focus-visible ~ .uh-bar label:nth-child(5) {
  outline: 2px solid hsl(186 85% 60%);
  outline-offset: 1px;
}

/* ---------- Module areas ---------- */

.uh-areas {
  max-width: 1320px;
  margin: 0 auto;
  padding: 40px clamp(16px, 5vw, 72px) 72px;
}

.uh-areas-head { margin-bottom: 40px; }

.uh-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 20px;
}

.uh-card {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 26px 24px 22px;
  border: 1px solid var(--uh-line);
  border-radius: var(--uh-radius);
  background:
    radial-gradient(120% 80% at 0% 0%, hsl(186 90% 50% / 0.07), transparent 60%),
    var(--uh-card);
  transition: transform 0.25s, box-shadow 0.25s, border-color 0.25s;
}

.uh-card:hover {
  transform: translateY(-3px);
  border-color: color-mix(in srgb, var(--uh-primary) 40%, transparent);
  box-shadow: var(--uh-shadow);
}

.uni-home .uh-card h3 { font-size: 21px; letter-spacing: -0.02em; }
.uni-home .uh-card h3 a { text-decoration: none; }

.uh-card p {
  flex: 1;
  margin: 0;
  color: var(--uh-ink-2);
  line-height: 1.6;
}

.uh-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.uni-home .uh-tags a {
  display: inline-block;
  padding: 3px 9px;
  border: 1px solid var(--uh-line);
  border-radius: 999px;
  color: var(--uh-primary);
  font: 500 12px var(--uh-mono);
  text-decoration: none;
}

.uni-home .uh-tags a:hover {
  border-color: var(--uh-primary);
}

.uh-artifacts {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px 24px;
  margin-top: 28px;
}

.uh-artifacts .uh-kicker { margin: 0; }

.uh-artifacts ul {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.uh-artifacts li {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 10px;
  padding: 8px 14px;
  border: 1px solid var(--uh-line);
  border-radius: 12px;
  background: var(--uh-card);
  font-size: 14px;
}

.uni-home .uh-artifacts code {
  padding: 0;
  background: none;
  color: var(--uh-primary);
  font-weight: 600;
}

.uh-artifacts span { color: var(--uh-ink-2); }

.uh-artifacts small {
  color: var(--uh-ink-2);
  font: 500 11px var(--uh-mono);
  opacity: 0.8;
}

/* ---------- AI agents ---------- */

.uh-agents {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  align-items: center;
  gap: 48px;
  max-width: calc(1320px - 2 * clamp(16px, 5vw, 72px));
  margin: 24px auto 0;
  padding: 40px;
  border: 1px solid var(--uh-line);
  border-radius: calc(var(--uh-radius) + 6px);
  background:
    radial-gradient(80% 100% at 100% 0%, hsl(186 90% 50% / 0.08), transparent 60%),
    var(--uh-bg-2);
}

.uni-home .uh-agents-text h3 {
  font-size: clamp(24px, 2.4vw, 32px);
  letter-spacing: -0.02em;
}

.uh-agents-text > p:not(.uh-kicker) {
  margin: 14px 0 0;
  color: var(--uh-ink-2);
  line-height: 1.6;
}

.uh-list {
  display: grid;
  gap: 10px;
  margin: 24px 0 0;
  padding: 0;
  list-style: none;
}

.uh-list li {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 4px 16px;
  padding: 10px 14px;
  border: 1px solid var(--uh-line);
  border-radius: 12px;
  background: var(--uh-card);
}

.uh-list span {
  color: var(--uh-ink-2);
  font: 500 12.5px var(--uh-mono);
}

/* ---------- Closing ---------- */

.uh-closing {
  padding: 96px clamp(16px, 5vw, 72px) 32px;
}

.uh-closing-panel {
  position: relative;
  isolation: isolate;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 28px;
  max-width: 1176px;
  margin: 0 auto;
  padding: 80px 24px 88px;
  border: 1px solid var(--uh-line);
  border-radius: 28px;
  background:
    radial-gradient(ellipse 90% 70% at 50% 100%, var(--uh-glow-1), transparent 75%),
    radial-gradient(ellipse 60% 45% at 50% 0%, var(--uh-glow-3), transparent 75%),
    linear-gradient(to bottom, var(--uh-card), var(--uh-bg-2));
  text-align: center;
}

.uh-closing-panel::before {
  content: '';
  position: absolute;
  inset: 0;
  z-index: -1;
  background-image:
    linear-gradient(to right, var(--uh-grid) 1px, transparent 1px),
    linear-gradient(to bottom, var(--uh-grid) 1px, transparent 1px);
  background-size: 56px 56px;
  mask-image: radial-gradient(ellipse 70% 80% at 50% 45%, #000 10%, transparent 70%);
  -webkit-mask-image: radial-gradient(ellipse 70% 80% at 50% 45%, #000 10%, transparent 70%);
}

.uni-home .uh-closing h2 { font-size: clamp(32px, 4.2vw, 56px); }
.uh-closing-panel .uh-ctas { justify-content: center; }

/* ---------- Responsive & motion ---------- */

@media (max-width: 1100px) {
  .uh-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}

@media (max-width: 960px) {
  .uh-hero,
  .uh-why,
  .uh-ui-body,
  .uh-api,
  .uh-agents {
    grid-template-columns: minmax(0, 1fr);
    gap: 40px;
  }
  .uh-hero { padding-top: 40px; padding-bottom: 64px; }
  .uh-why { padding-top: 72px; }
  .uh-api-results li::before { display: none; }
  .uh-agents { margin: 24px 16px 0; padding: 24px 16px; }
}

@media (max-width: 640px) {
  .uh-grid { grid-template-columns: minmax(0, 1fr); }
  .uni-home .uh-code { font-size: 12px; }
  .uh-strip li { font-size: 17px; }
  .uh-ui-head h2 em { white-space: normal; }
  .uh-test-code .uh-bar i { display: none; }
  .uh-test-code .uh-tabs { flex-wrap: wrap; gap: 2px; margin-left: 0; }
  .uh-test-code .uh-tabs label { padding: 3px 7px; }
}

@media (prefers-reduced-motion: reduce) {
  .uh-aurora span,
  .uh-shimmer,
  .uh-api-results li::before {
    animation: none;
  }
}
</style>
