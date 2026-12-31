# sbt-uni plugin

`sbt-uni` is Uni's sbt 2.x plugin. It has four features:

- **HTTP and RPC client generation.** Turn a Scala 3 service trait into a typed client at build
  time. See [RPC](/http/rpc) for the full guide.
- **Background fork-run.** Start your application in a forked JVM, and relaunch it on every code
  change with `~uniRestart`.
- **OpenAPI generation.** Write `openapi.yaml` for your `@Endpoint` routers with `uniOpenAPI`.
- **uni-ui stylesheet.** Copy `uni-ui.css` of the [uni-ui](/dom/ui) components into your web
  assets with `uniUiCss`.

::: tip sbt 2.x
The plugin runs on sbt 2.x only. It isn't published for sbt 1.x.

Declare the `uni` library only in `build.sbt`. If you add it to `project/plugins.sbt`, it replaces
the Uni version that the plugin loads, and sbt can't load the build.
:::

## Installation

In `project/plugins.sbt`:

```scala
// project/plugins.sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
addSbtPlugin("org.wvlet.uni" % "sbt-uni" % "__UNI_VERSION__")
```

`UniPlugin` isn't a triggered plugin, so enable it on each project that uses it:

```scala
lazy val app = project
  .enablePlugins(UniPlugin)
```

## Background fork-run

`uniRestart` runs your application in a forked JVM in the background, so the sbt shell stays free.
It works like the `reStart` task of [sbt-revolver](https://github.com/spray/sbt-revolver). A new
run stops the previous one first, so it fits sbt's file watch:

```
sbt> ~app/uniRestart
```

`~uniRestart` recompiles and relaunches the process whenever a source file changes. Without the
`~`, `uniRestart` starts or restarts the app once.

| Task         | Description                                              |
| ------------ | -------------------------------------------------------- |
| `uniRestart` | Start or restart the app in a background forked JVM      |
| `uniStop`    | Stop the running app (kills the forked JVM)              |
| `uniStatus`  | Report whether the app is currently running              |

sbt also stops the forked JVM when you `reload` the build or quit sbt.

### Passing arguments

The arguments after `uniRestart` go to your application's `main`. Arguments after a `---`
separator become JVM options for the forked process instead:

```
sbt> app/uniRestart --port 8080 --- -Xmx512m -Dconfig.file=dev.conf
```

Here `--port 8080` reaches `main(args)`, and `-Xmx512m` and the `-D` property configure the
forked JVM. To set default arguments, use `uniRestartArgs`:

```scala
uniRestartArgs := Seq("--port", "8080")
```

### Working directory

The forked process starts from the project's base directory. To run the app from another
directory, such as one that holds config or static assets, set `uniRestart / baseDirectory`:

```scala
uniRestart / baseDirectory := baseDirectory.value / "server"
```

### Main class

The plugin finds the main class from `Compile / run / mainClass`. When a project has several
`main` methods, set the one to fork:

```scala
uniRestart / mainClass := Some("com.example.MyServer")
```

### Settings reference

| Setting                     | Type          | Default                          | Description                                          |
| --------------------------- | ------------- | -------------------------------- | ---------------------------------------------------- |
| `uniRestart / mainClass`    | `Option[String]` | from `Compile / run / mainClass` | Main class to fork                                |
| `uniRestart / baseDirectory`| `File`        | project base directory           | Working directory of the forked JVM                  |
| `uniRestart / javaOptions`  | `Seq[String]` | project `javaOptions`            | JVM options for the forked process                   |
| `uniRestart / envVars`      | `Map[String,String]` | project `envVars`         | Environment variables for the forked process         |
| `uniRestartArgs`            | `Seq[String]` | `Seq.empty`                      | Default program arguments                            |
| `uniRestartForkOptions`     | `ForkOptions` | derived from the above           | Full fork configuration (advanced override)          |
| `uniRestartLogTag`          | `String`      | project ID                       | Prefix tagging the forked app's console output       |
| `uniRestartColors`          | `Seq[String]` | basic colors + underlined        | Console colors assigned to background apps           |

::: tip Moving from sbt-revolver
The task names differ from sbt-revolver's, so both plugins can run in one build. `reStart` maps to
`uniRestart`, `reStop` to `uniStop`, and `reStatus` to `uniStatus`.
:::

## HTTP/RPC client generation

Enable `UniPlugin`, depend on the project that defines the service trait, and list your generation
targets:

```scala
lazy val app = project
  .enablePlugins(UniPlugin)
  .dependsOn(api) // project containing the service trait
  .settings(
    uniHttpClients := Seq("com.example.api.UserService:rpc")
  )
```

The next `compile` generates and compiles the clients. The generator runs the Uni release that your
app depends on, also for Scala.js and Scala Native apps. See [RPC](/http/rpc) for the target format
and the generated client API.

| Setting                | Type          | Default                  | Description                            |
| ---------------------- | ------------- | ------------------------ | -------------------------------------- |
| `uniHttpClients`       | `Seq[String]` | `Seq.empty`              | Generation targets (`fqcn:type[:pkg]`) |
| `uniHttpCodegenOutDir` | `File`        | `Compile / sourceManaged`| Output directory for generated code    |
| `uniHttpCodegenVersion` | `String`     | Uni in `libraryDependencies` | Uni release that runs the generator |

## OpenAPI generation

`uniOpenAPI` writes an OpenAPI document for your `@Endpoint` routers. It runs the Uni version that your app depends on.

```scala
lazy val server = project
  .enablePlugins(UniPlugin)
  .settings(
    uniOpenAPIRouters   := Seq("com.example.api.Routes.router"),
    uniOpenAPITargetDir := baseDirectory.value / "doc"
  )
```

`sbt server/uniOpenAPI` writes `doc/openapi.yaml`, and `package` regenerates it. See [OpenAPI](../http/openapi.md#with-sbt-uni) for all settings and for how routes map to the document.

| Setting | Default | Description |
|---|---|---|
| `uniOpenAPIRouters` | Empty. The task does nothing | Scala objects, or object members, that return a `Router` |
| `uniOpenAPITitle` | project `name` | `info.title` |
| `uniOpenAPIVersion` | project `version` | `info.version` |
| `uniOpenAPISchemaPackagePrefix` | `None` | Package prefix stripped from schema names |
| `uniOpenAPIErrorResponses` | `Seq(400, 500)` | Error statuses every operation lists |
| `uniOpenAPIFormat` | `yaml` | `yaml` or `json` |
| `uniOpenAPITargetDir` | `target.value / "openapi"` | Output directory |

## uni-ui stylesheet

`uniUiCss` copies `uni-ui.css` of the [uni-ui](/dom/ui) components into a file that your app's
stylesheet can `@import`. Enable `UniPlugin` on the Scala.js project that depends on `uni`, and set
`uniUiCssFile`:

```scala
lazy val app = project
  .enablePlugins(ScalaJSPlugin, UniPlugin)
  .settings(
    libraryDependencies += "org.wvlet.uni" %% "uni" % "__UNI_VERSION__",
    uniUiCssFile := baseDirectory.value / "web" / "uni-ui.css"
  )
```

The task runs after every `compile`, so the copy matches the Uni version that the app links. With
Vite's Scala.js plugin, `vite dev` and `vite build` compile and so update the copy too.

| Setting | Default | Description |
|---|---|---|
| `uniUiCssFile` | Not set. Nothing is copied | Where the stylesheet is copied |
