# Desktop Apps (Electron)

Build [Electron](https://www.electronjs.org/) desktop apps with Uni and Scala.js, and let the UI
call services in the main process with Uni's [RPC](/http/rpc). The calls go over Electron's IPC,
so the app opens no HTTP server and no ports.

The transport is in the `wvlet.uni.electron` package and runs on Scala.js only. A complete, runnable reference app is in
[`examples/electron-app`](https://github.com/wvlet/uni/tree/main/examples/electron-app).

::: tip New to this?
Start with the [Electron tutorial](/http/electron-tutorial), which sets up an app from an empty
directory. This page is the API reference for the pieces the tutorial uses.
:::

## How it fits together

Electron runs three contexts. Uni runs in two of them, and a short hand-written preload script bridges them:

```mermaid
sequenceDiagram
    participant R as Renderer · Chromium
    participant P as Preload bridge
    participant M as Main · Node.js
    Note over R: ElectronRenderer.install()<br/>Http.client.newAsyncClient
    R->>P: window.uniRPC.request(payload)
    P->>M: ipcRenderer.invoke('uni-rpc', payload)
    Note over M: RPCDispatcher → RPCRouter<br/>your service impl
    M-->>P: response payload
    P-->>R: Promise resolves
```

The main process dispatches requests through the same `RPCDispatcher` that the HTTP server uses,
so your existing service traits and clients work unchanged.

## The shared service

Define the service trait once and share it between both processes. Return `Rx[A]` to keep calls
asynchronous:

```scala
import wvlet.uni.rx.Rx

case class CounterState(value: Int)

trait CounterApi:
  def get(): Rx[CounterState]
  def increment(amount: Int): Rx[CounterState]
  def reset(): Rx[CounterState]
```

## Main process

Implement the service and register it on Electron's `ipcMain`. JavaScript passes the Electron
objects in as values, so the Scala module never calls `require("electron")`:

```scala
import wvlet.uni.electron.ElectronRPCServer
import wvlet.uni.http.rpc.RPCRouter
import wvlet.uni.rx.Rx
import scala.scalajs.js
import scala.scalajs.js.annotation.JSExportTopLevel

class CounterApiImpl extends CounterApi:
  private var value = 0
  def get(): Rx[CounterState]                  = Rx.single(CounterState(value))
  def increment(amount: Int): Rx[CounterState] = { value += amount; Rx.single(CounterState(value)) }
  def reset(): Rx[CounterState]                = { value = 0; Rx.single(CounterState(value)) }

object MainProcess:
  @JSExportTopLevel("startMainProcess")
  def startMainProcess(ipcMain: js.Dynamic): Unit =
    ElectronRPCServer.serve(ipcMain, RPCRouter.of[CounterApi](CounterApiImpl()))
```

Pass several routers to serve multiple services over the one channel:
`ElectronRPCServer.serve(ipcMain, RPCRouter.of[A](a), RPCRouter.of[B](b))`.

Electron delivers IPC calls from every frame of every window, including embedded iframes. By
default, the server accepts calls only from top-level frames. A rejected call fails with
`PERMISSION_DENIED_U14`. To accept calls only from your own pages, use `ElectronRPCServerConfig`:

```scala
import wvlet.uni.electron.ElectronRPCServerConfig

ElectronRPCServer.serve(
  ipcMain,
  ElectronRPCServerConfig()
    .withAllowedOrigins("file://", "http://localhost:5173"), // packaged app + Vite dev server
  RPCRouter.of[CounterApi](CounterApiImpl())
)
```

An origin matches the sender frame URL as a prefix at a path boundary, so `http://localhost:5173`
does not match `http://localhost:51730`. `withSenderFilter(frame => ...)` adds your own check of the
`WebFrameMain`. `withAllowSubFrames(true)` accepts calls from iframes.

The JavaScript main entry passes `ipcMain` to Scala when the app is ready:

```js
import { app, ipcMain } from 'electron'
import { startMainProcess } from 'scalajs:main.js'

app.whenReady().then(() => {
  startMainProcess(ipcMain)
  // … createWindow() …
})
```

## Preload bridge

The preload script exposes the function that the renderer transport calls. Keep context isolation on:

```js
import { contextBridge, ipcRenderer } from 'electron'

contextBridge.exposeInMainWorld('uniRPC', {
  request: (payload) => ipcRenderer.invoke('uni-rpc', payload)
})
```

### Streaming calls

[Streaming calls](./rpc#streaming-results) with `rpc.stream` need a second function, `stream`. The main
process answers each call on `uni-rpc-stream-event` with the call's id and a message, until an `end`
or `error` message. One listener serves all calls:

```js
const streams = new Map()
// Unique per page load: a reload keeps the webContents, and a stream from the old page may still run
const pageId = Math.random().toString(36).slice(2)
let nextStreamId = 0
ipcRenderer.on('uni-rpc-stream-event', (_event, id, message) => {
  const onMessage = streams.get(id)
  if (!onMessage) return
  if (message.kind === 'end' || message.kind === 'error') streams.delete(id)
  onMessage(message)
})

contextBridge.exposeInMainWorld('uniRPC', {
  request: (payload) => ipcRenderer.invoke('uni-rpc', payload),
  stream: (payload, onMessage) => {
    const id = `${pageId}-${++nextStreamId}`
    streams.set(id, onMessage)
    ipcRenderer.send('uni-rpc-stream', id, payload)
    // Called when the renderer cancels the call: the server stops the stream
    return () => {
      if (streams.delete(id)) ipcRenderer.send('uni-rpc-stream-cancel', id)
    }
  }
})
```

Make the ids unique per page load, as `pageId` does: a reload keeps the window's `webContents`, so a
stream the old page started can still be sending. `ElectronRPCServer.serve` listens on the stream
channel too, with the same sender checks as `request`.

The function `stream` returns cancels the call: the renderer calls it when the `Rx` from
`rpc.stream` is cancelled, and the server then cancels the method's `Rx`. The server also cancels a
window's streams when the window loads another page or is destroyed.

## Renderer

Call `ElectronRenderer.install()` once at startup. After that, every `Http.client.newAsyncClient`
and every generated RPC `AsyncClient` sends through the IPC bridge:

```scala
import wvlet.uni.electron.ElectronRenderer
import wvlet.uni.http.Http
import wvlet.uni.http.rpc.RPCClient
import scala.scalajs.js.annotation.JSExportTopLevel

object RendererApp:
  // Lazy: the HTTP client must be created after install() sets the channel factory
  private lazy val rpc = RPCClient.of[CounterApi].newAsyncClient(Http.client.newAsyncClient)

  @JSExportTopLevel("startRenderer")
  def startRenderer(): Unit =
    ElectronRenderer.install() // wires window.uniRPC as the HTTP channel factory
    rpc.call[CounterState]("increment", 1).run { state =>
      println(s"counter = ${state.value}")
    }
```

`install()` uses `window.uniRPC` by default. If your preload exposes another name, pass that
bridge object: `ElectronRenderer.install(myBridge)`.

If the same renderer also runs in a plain browser, call `ElectronRenderer.installIfAvailable()`
instead. When `window.uniRPC` exists, it installs the IPC channel and returns `true`. Otherwise it
returns `false`, and the client keeps its default `fetch` channel to the web server:

```scala
val overIPC = ElectronRenderer.installIfAvailable()
```

::: tip Async only
The Electron channel supports only async calls.
Use `Http.client.newAsyncClient`. `newSyncClient` throws.
:::

## Calling the renderer from the main process

Some services run in the renderer because they need the page, such as a
[`UiAgent`](../dom/agents) that reads the DOM. The main process calls them over a reverse
channel with the same payloads. It sends `(id, request)` on `uni-rpc-reverse` to one window's
`webContents`, and the renderer answers `(id, response)` on `uni-rpc-reverse-reply`.

The preload needs one more function, `serve`. The listener starts with the page, so a call that
arrives before the renderer serves gets `503` (`UNAVAILABLE_I2`) at once:

```js
let reverseHandler = null
ipcRenderer.on('uni-rpc-reverse', async (_event, id, payload) => {
  let response = { status: 503, headers: {}, body: '' }
  try {
    if (reverseHandler) response = await reverseHandler(payload)
  } catch (e) {
    // Always reply, so the main process never waits for an answer that won't come
    response = { status: 500, headers: {}, body: '' }
  }
  ipcRenderer.send('uni-rpc-reverse-reply', id, response)
})

contextBridge.exposeInMainWorld('uniRPC', {
  request: (payload) => ipcRenderer.invoke('uni-rpc', payload),
  serve: (handler) => {
    reverseHandler = handler
  }
})
```

The renderer serves routers, and the main process calls them through a client bound to the window:

```scala
import wvlet.uni.electron.{ElectronMain, ElectronRenderer}

// Renderer
ElectronRenderer.serve(RPCRouter.of[PageApi](PageApiImpl()))

// Main process: ipcMain and win.webContents are handed in from JavaScript
val client = ElectronMain.newAsyncClient(ipcMain, webContents)
RPCClient.of[PageApi].newAsyncClient(client).call[String]("title")
```

- A reply counts only when it comes from that `webContents`' top-level frame and names a waiting
  call.
- A waiting call fails with `UNAVAILABLE_I2` when the window closes or its page reloads.
- A waiting call fails with `DEADLINE_EXCEEDED_I4` after `ElectronMainChannelConfig().withTimeoutMillis(ms)`.
  The default is 120 seconds. With `noTimeout`, the call waits as long as the page lives.
- The client does not retry, so a call cut off by a reload never runs twice.
- This direction does not support streaming.
- To test the renderer side, use `ElectronTestbed`: call `ElectronRenderer.serve(testbed.bridge(), router)`,
  then call the router through `testbed.newMainClient()`.

The [uni-harness example](https://github.com/wvlet/uni/tree/main/examples/uni-harness) uses this
for its agent bridge: `pnpm dev:agent` starts a local MCP endpoint in the main process that forwards
each `UiAgentApi` tool call to the renderer's `UiAgent`.

## Build pipeline

The example uses [`electron-vite`](https://electron-vite.org/) with
[`@scala-js/vite-plugin-scalajs`](https://www.scala-js.org/doc/tutorial/scalajs-vite.html). The
plugin links a Scala.js sbt project and exposes it to the bundle as `import 'scalajs:main.js'`. Its
`projectID` selects the project, here `main` and `renderer`:

```js
// electron.vite.config.mjs
import { defineConfig, externalizeDepsPlugin } from 'electron-vite'
import scalaJSPlugin from '@scala-js/vite-plugin-scalajs'

export default defineConfig({
  main:     { plugins: [externalizeDepsPlugin(), scalaJSPlugin({ cwd: '.', projectID: 'main' })] },
  preload:  { plugins: [externalizeDepsPlugin()] },
  renderer: { plugins: [scalaJSPlugin({ cwd: '.', projectID: 'renderer' })] }
})
```

Both Scala.js projects emit ES modules and export functions instead of running a `main` initializer:

```scala sbt
scalaJSLinkerConfig ~= { _.withModuleKind(ModuleKind.ESModule) }
scalaJSUseMainModuleInitializer := false
```

Then:

```bash
pnpm dev       # electron-vite: compile Scala.js, start the renderer dev server, launch Electron
pnpm package   # electron-vite build, then electron-builder → installers in dist/
```

[`electron-builder`](https://www.electron.build/) packages the app as dmg, nsis, or AppImage installers.

## App size

An Electron app ships its own copy of Chromium. Chromium is most of the app's size, and it gives you
the same engine, rendering, and DevTools on every OS. Uni and the app code take a few MB. To trim the
app, keep only the languages your UI supports, and minify the Scala.js output:

```yaml
# electron-builder.yml
compression: maximum
electronLanguages:
  - en
```

```js
// electron.vite.config.mjs — Scala.js output is not minified by default in main/renderer builds
main:     { plugins: [...], build: { minify: true } },
renderer: { plugins: [...], build: { minify: true } }
```

Other levers:

- **Build one architecture per installer.** A universal macOS build for arm64 and x64 has two
  copies of Chromium. `electron-builder` builds for the host architecture unless you ask for
  `universal`.
- **Choose the shell that fits.** Electron fits apps that need a predictable engine. When download
  size matters more than engine consistency, shells that use the OS's own WebView, such as
  [Tauri](https://tauri.app/), are a good choice. Uni RPC services also run over HTTP with
  [`Http.server`](/http/).

The full project, with the sbt build, Vite config, preload, and packaging, is in
[`examples/electron-app`](https://github.com/wvlet/uni/tree/main/examples/electron-app).

For a larger template, see [`examples/uni-harness`](https://github.com/wvlet/uni/tree/main/examples/uni-harness).
It is a chat workspace whose renderer and service run as an Electron app and as a web app. The
renderer uses IPC when the preload bridge exists, and fetch otherwise.
