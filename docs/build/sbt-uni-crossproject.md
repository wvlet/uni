# sbt-uni-crossproject plugin

`sbt-uni-crossproject` cross-builds one source tree for the JVM, Scala.js, and Scala Native on
sbt 2.x. It follows the API of
[portable-scala/sbt-crossproject](https://github.com/portable-scala/sbt-crossproject) and covers
the parts that Uni uses: `crossProject(...)` with the `CrossType.Pure` layout. Shared sources go in
`<base>/src`, and platform-specific code goes in `<base>/.jvm`, `.js`, and `.native`.

::: warning sbt 2.x only
The plugin runs on sbt 2.x only. On sbt 1.x, use `sbt-crossproject`.
:::

One plugin defines all three platforms, so you don't add separate Scala.js and Scala Native
cross-project plugins.

## Installation

In `project/plugins.sbt`, add the Scala.js and Scala Native plugins and this one:

```scala
// project/plugins.sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
addSbtPlugin("org.scala-js"     % "sbt-scalajs"          % "1.22.0")
addSbtPlugin("org.scala-native" % "sbt-scala-native"     % "0.5.14")
addSbtPlugin("org.wvlet.uni"    % "sbt-uni-crossproject" % "__UNI_VERSION__")
```

The plugin is triggered automatically, so `crossProject`, the platforms, and `CrossType` are
available in `build.sbt` without `enablePlugins`.

## Usage

```scala
lazy val core = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Pure)
  .in(file("core"))
  .settings(/* shared settings */)
  .jvmSettings(/* JVM-only */)
  .jsSettings(/* Scala.js-only */)
  .nativeSettings(/* Scala Native-only */)

lazy val app = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .crossType(CrossType.Pure)
  .in(file("app"))
  .dependsOn(core, core % "test")
```

Assign `crossProject` directly to a `val`. Like sbt's own `project`, it takes the project ID from
the `val` name. So `val core = ...` defines the sub-projects `coreJVM`, `coreJS`, and `coreNative`.
To aggregate or depend on one platform, use `core.jvm`, `core.js`, or `core.native`:

```scala
lazy val root = project
  .in(file("."))
  .aggregate(core.jvm, core.js, core.native, app.jvm, app.js, app.native)
```

Run the tests of one platform with `sbt coreJVM/test`.

::: tip sbt 2.x dependencies
On sbt 2.x, `%%` adds the platform suffix, `_sjs1` for Scala.js and `_native0.5` for Native. Use
`%%` for cross-platform library dependencies inside `.settings(...)`.
:::

## Directory layout (`CrossType.Pure`)

```
core
├── .js      // core/.js/src/main/scala     — Scala.js-only sources
├── .jvm     // core/.jvm/src/main/scala     — JVM-only sources
├── .native  // core/.native/src/main/scala  — Scala Native-only sources
└── src      // core/src/main/scala          — shared across all platforms
             // core/src/main/scala-3, scala-2.13, ... — shared, version-specific
```

Shared sources live under `<base>/src`. When `crossPaths` is on, which is the default, the plugin
also reads shared sources for one Scala version, such as `src/main/scala-3`. Tests follow the same
structure under `src/test`.

## Supported API

| Method                                            | Description                                                    |
| ------------------------------------------------- | ------------------------------------------------------------- |
| `.crossType(CrossType.Pure \| CrossType.Full)`    | Choose the directory layout (default `Pure`)                  |
| `.in(file("..."))`                                | Set the cross-project base directory                          |
| `.settings(...)`                                  | Settings applied to every platform project                    |
| `.jvmSettings` / `.jsSettings` / `.nativeSettings`| Settings applied to one platform only                         |
| `.configure(...)` / `.jvmConfigure` / `.jsConfigure` / `.nativeConfigure` | Apply `Project => Project` transforms       |
| `.enablePlugins(...)` / `.disablePlugins(...)`    | Enable or disable sbt plugins on every platform project       |
| `.dependsOn(other, other % "test")`               | Depend on another cross-project, optionally scoped to a config|
| `.aggregate(other)`                               | Aggregate another cross-project                               |
| `.configs(...)`                                   | Add sbt configurations to every platform project              |
| `.configurePlatforms(platforms*)(f)`              | Apply a `Project => Project` transform to the given platforms |
| `.jvm` / `.js` / `.native`                        | The underlying single-platform `Project` for that platform    |

The plugin supports the `CrossType.Pure` and `CrossType.Full` layouts. It doesn't support sources
shared by only some platforms, the `Dummy` layout, or `withoutSuffixFor`.
