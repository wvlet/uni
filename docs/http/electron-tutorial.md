# Electron tutorial: build a desktop app from scratch

In this tutorial, you build a small Electron desktop app with Uni and Scala.js, starting from an
empty directory. The UI, called the renderer, calls a service in the main process with Uni's
[RPC](/http/rpc). The calls go over Electron IPC, so the app opens no HTTP server and no ports.

At the end, you have a counter window. Each button click makes an RPC call to the main process. For the API reference behind each piece, see [Desktop Apps
(Electron)](/http/electron). The finished project is in
[`examples/electron-app`](https://github.com/wvlet/uni/tree/main/examples/electron-app). For a fuller
app built the same way, see [`examples/uni-harness`](https://github.com/wvlet/uni/tree/main/examples/uni-harness).

## What you build

Electron runs three contexts. Uni runs in two of them, and a short hand-written preload script bridges them:

```mermaid
sequenceDiagram
    participant R as Renderer · Scala.js
    participant P as Preload bridge
    participant M as Main · Scala.js
    R->>P: window.uniRPC.request(payload)
    P->>M: ipcRenderer.invoke('uni-rpc', payload)
    Note over M: ElectronRPCServer.serve(ipcMain)<br/>RPCRouter.of CounterApi → CounterApiImpl
    M-->>P: response payload
    P-->>R: Promise resolves
```

## Prerequisites

- JDK 24 or later, and `sbt` on your `PATH`. The Scala.js Vite plugin runs `sbt`.
- Node.js 20 or later, and `pnpm` or npm.

## Step 1: the sbt build

Create three Scala.js modules: a shared `api`, the `main` process, and the `renderer`. All three emit
ES modules for Vite to bundle, and export functions instead of running a `main`:

```scala sbt
// build.sbt
val uniVersion = sys.props.getOrElse("uni.version", "__UNI_VERSION__")
val scala3     = "__SCALA_VERSION__"

ThisBuild / scalaVersion := scala3

lazy val commonSettings = Seq(
  scalaVersion := scala3,
  scalaJSLinkerConfig ~= { _.withModuleKind(ModuleKind.ESModule) },
  scalaJSUseMainModuleInitializer := false,
  resolvers += "wvlet" at "https://repo.wvlet.org/maven2",
  libraryDependencies += "org.wvlet.uni" %%% "uni" % uniVersion
)

lazy val api      = project.in(file("api")).enablePlugins(ScalaJSPlugin).settings(commonSettings)
lazy val main     = project.in(file("main")).enablePlugins(ScalaJSPlugin).settings(commonSettings).dependsOn(api)
lazy val renderer = project.in(file("renderer")).enablePlugins(ScalaJSPlugin).settings(commonSettings).dependsOn(api)
```

```scala sbt
// project/plugins.sbt
addSbtPlugin("org.scala-js" % "sbt-scalajs" % "1.22.0")
```

```
// project/build.properties
sbt.version=1.12.13
```

## Step 2: the shared service

Define the RPC service once in `api`. Both processes depend on it. Return `Rx[A]` to keep calls
asynchronous:

```scala
// api/src/main/scala/example/api/CounterApi.scala
package example.api

import wvlet.uni.rx.Rx

case class CounterState(value: Int)

trait CounterApi:
  def get(): Rx[CounterState]
  def increment(amount: Int): Rx[CounterState]
  def reset(): Rx[CounterState]
```

## Step 3: the main process

Implement the service and register it on Electron's `ipcMain`. JavaScript passes `ipcMain` in as a
value, so the Scala module never calls `require("electron")`:

```scala
// main/src/main/scala/example/main/MainProcess.scala
package example.main

import example.api.{CounterApi, CounterState}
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
  @JSExportTopLevel("wireMainProcess")
  def wireMainProcess(ipcMain: js.Dynamic): Unit =
    ElectronRPCServer.serve(ipcMain, RPCRouter.of[CounterApi](CounterApiImpl()))
```

The Electron main entry, in plain JavaScript, creates the window. When the app is ready, it passes
`ipcMain` to the Scala module:

```js
// src/main/index.js
import { app, BrowserWindow, ipcMain } from 'electron'
import { join } from 'node:path'
import { wireMainProcess } from 'scalajs:main.js'

function createWindow() {
  const win = new BrowserWindow({
    width: 480,
    height: 380,
    webPreferences: {
      // electron-vite emits an ESM preload (.mjs) because package.json is "type": "module".
      preload: join(__dirname, '../preload/index.mjs'),
      contextIsolation: true,
      nodeIntegration: false,
      // ESM preloads require the sandbox off; the contextBridge boundary still isolates the renderer.
      sandbox: false
    }
  })
  if (process.env.ELECTRON_RENDERER_URL) win.loadURL(process.env.ELECTRON_RENDERER_URL)
  else win.loadFile(join(__dirname, '../renderer/index.html'))
}

app.whenReady().then(() => {
  wireMainProcess(ipcMain) // register the RPC services before opening any window
  createWindow()
  app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow() })
})
app.on('window-all-closed', () => { if (process.platform !== 'darwin') app.quit() })
```

## Step 4: the preload bridge

The preload script exposes the one function that the renderer transport calls. Context isolation
stays on, so the renderer gets no direct Node.js access:

```js
// src/preload/index.js
import { contextBridge, ipcRenderer } from 'electron'

contextBridge.exposeInMainWorld('uniRPC', {
  request: (payload) => ipcRenderer.invoke('uni-rpc', payload)
})
```

## Step 5: the renderer

Call `ElectronRenderer.install()` once at startup. After that, every async client, including
generated RPC clients, sends over IPC. The renderer builds the client from the shared trait and
renders the UI with `wvlet.uni.dom`:

```scala
// renderer/src/main/scala/example/renderer/RendererApp.scala
package example.renderer

import example.api.{CounterApi, CounterState}
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.electron.ElectronRenderer
import wvlet.uni.http.Http
import wvlet.uni.http.rpc.RPCClient
import wvlet.uni.rx.{Rx, RxVar}
import scala.language.implicitConversions
import scala.scalajs.js.annotation.JSExportTopLevel

object RendererApp:
  @JSExportTopLevel("main")
  def main(): Unit =
    ElectronRenderer.install() // wire window.uniRPC as the HTTP channel factory
    CounterUI().renderTo("app")

class CounterUI extends RxElement:
  // Lazy: the HTTP client must be created after install() sets the channel factory
  private lazy val rpc = RPCClient.of[CounterApi].newAsyncClient(Http.client.newAsyncClient)

  private val count = Rx.variable(0)

  override def render: RxElement = div(
    h1("Uni Counter"),
    p(count.map(_.toString)), // re-renders when count changes
    button(
      onclick -> { () => rpc.call[CounterState]("increment", 1).run(show) },
      "+1"
    )
  )

  private def show(s: CounterState): Unit = count := s.value

  override def onMount(node: Any): Unit =
    rpc.call[CounterState]("get").run(show)
```

The renderer HTML loads the Scala.js module and provides the mount point:

```html
<!-- src/renderer/index.html -->
<!doctype html>
<html lang="en">
  <head>
    <meta charset="UTF-8" />
    <title>Uni Electron Counter</title>
  </head>
  <body>
    <div id="app"></div>
    <script type="module" src="./index.js"></script>
  </body>
</html>
```

```js
// src/renderer/index.js
import { main } from 'scalajs:main.js'
main()
```

::: tip Styling
The example styles the renderer with [Tailwind CSS](https://tailwindcss.com/) v4 through
`@tailwindcss/vite`. Its `@source` points at the Scala sources, so Tailwind finds the `cls` class
strings in `RendererApp.scala`. Plain CSS works too.
:::

## Step 6: the build pipeline

[`electron-vite`](https://electron-vite.org/) runs the three Vite builds for main, preload, and
renderer. [`@scala-js/vite-plugin-scalajs`](https://www.scala-js.org/doc/tutorial/scalajs-vite.html)
links a Scala.js project and exposes it as `import 'scalajs:main.js'`. Its `projectID` selects the sbt
project:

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

```json
// package.json
{
  "name": "uni-electron-example",
  "version": "0.1.0",
  "type": "module",
  "main": "out/main/index.js",
  "scripts": {
    "dev": "electron-vite dev",
    "build": "electron-vite build",
    "package": "electron-vite build && electron-builder"
  },
  "devDependencies": {
    "@scala-js/vite-plugin-scalajs": "^1.0.0",
    "electron": "^34.0.0",
    "electron-builder": "^25.1.8",
    "electron-vite": "^2.3.0",
    "vite": "^5.4.11"
  },
  "pnpm": { "onlyBuiltDependencies": ["electron", "esbuild"] }
}
```

## Step 7: run and package

```bash
pnpm install
pnpm dev       # compiles Scala.js, starts the renderer dev server, launches Electron (hot reload)
```

A window opens with the counter. Click a button, and the count changes. Each click is an RPC call
to the main process, which owns the counter.

To build dmg, nsis, or AppImage installers with [electron-builder](https://www.electron.build/), run:

```bash
pnpm package   # → installers under dist/
```

## Common problems

- **ESM preload path.** With `"type": "module"`, electron-vite emits the preload as
  `index.mjs`. Point `preload:` at `../preload/index.mjs`, and set `sandbox: false`. An ESM preload
  does not load in a sandboxed renderer, and `contextIsolation` still isolates the renderer.

- **Async calls only.** The Electron channel has no synchronous calls, so use
  `Http.client.newAsyncClient`. `newSyncClient` throws.

## Where to go next

- [Desktop Apps (Electron)](/http/electron) is the transport reference.
- [RPC](/http/rpc) covers services, generated clients, and error handling.
- [`examples/electron-app`](https://github.com/wvlet/uni/tree/main/examples/electron-app) is the
  complete project for this tutorial.
- [`examples/uni-harness`](https://github.com/wvlet/uni/tree/main/examples/uni-harness) is a larger
  template, a chat workspace built on the same pieces:
  - The same renderer runs in Electron and in a plain browser. `ElectronRenderer.installIfAvailable()`
    selects IPC when the preload bridge exists, and fetch otherwise.
  - The web build serves the service and the built renderer from one `Http.server`, with
    `StaticFiles` and an SPA fallback.
  - Its components are tested in headless Chromium with `DomTestSupport` from uni-test. See
    [Testing components](/dom/testing).
