# sbt-uni-javadoc plugin

`sbt-uni-javadoc` shrinks the `-javadoc.jar` that your build publishes, so a release stays within [Maven Central's publishing limits](https://central.sonatype.org/publish/maven-central-publishing-limits/).
It works for any sbt 2.x project, with or without the Uni library.

## When to use it

Maven Central caps how much each organization can publish per month, and Scaladoc output is often
the largest part of a Scala release. Maven Central still requires a `-javadoc.jar` for every
artifact, so you can't drop the jar. Use this plugin in these cases:

- Your organization publishes many artifacts or frequent releases and is close to the limit.
- You cross-build for Scala.js or Scala Native, whose Scaladoc repeats the API of the JVM artifact.
- You publish sbt plugins, whose users read guides instead of Scaladoc.

::: warning sbt 2.x only
The plugin runs on sbt 2.x only.
:::

## Installation

In `project/plugins.sbt`:

```scala
// project/plugins.sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
addSbtPlugin("org.wvlet.uni" % "sbt-uni-javadoc" % "__UNI_VERSION__")
```

The plugin also brings in [sbt-salad-days](https://github.com/sbt/sbt-salad-days), which removes
fonts and `inkuire.js` from Scaladoc output. If that is all you need, sbt-salad-days alone is a
good choice. This plugin adds the reductions below.

Nothing else changes until you add a setting, so you choose which artifacts get which javadoc.
Each setting below is a `Seq[Setting[?]]` that you add to a project's settings.

## Settings

### `minimizeScaladoc`: keep the full Scaladoc in less space

```scala
lazy val core = project
  .settings(minimizeScaladoc)
```

Scaladoc puts the whole side menu in every HTML page. `minimizeScaladoc` adds
`-dynamic-side-menu`, which writes the menu once to `dynamicSideMenu.json` and renders it with
JavaScript. The setting also fixes the side-menu links for docs served below the root of a host,
as on javadoc.io.

On Scala 2, the setting does nothing, so you can add it to settings shared by Scala 2 and Scala 3
builds.

### `minimizeJavadoc`: link Scala.js and Native artifacts to the JVM Scaladoc

```scala
lazy val core = crossProject(JVMPlatform, JSPlatform, NativePlatform)
  .settings(minimizeScaladoc)
  .jsSettings(minimizeJavadoc)
  .nativeSettings(minimizeJavadoc)
```

For a Scala.js or Scala Native artifact whose JVM artifact is also published, the jar holds only
`index.html` and `README.md`. They link to the JVM artifact's Scaladoc on javadoc.io and to
`javadocSiteUrl`. Scaladoc doesn't run, so the release build is faster too.

Don't add `minimizeJavadoc` to a module that is Scala.js or Native only. Its Scaladoc is the only
place where its API is published.

### `minimizePluginJavadoc`: link to the guide and the source

```scala
lazy val plugin = project
  .enablePlugins(SbtPlugin)
  .settings(minimizePluginJavadoc)
```

For sbt plugins and other artifacts that users learn from guides, the jar holds only `index.html`
and `README.md`, which link to `javadocSiteUrl` and `javadocSourceUrl`.

To link to one guide page and one source directory, pass their paths:

```scala
lazy val plugin = project
  .enablePlugins(SbtPlugin)
  .settings(
    minimizePluginJavadoc(guide = "build/my-plugin", sourceDir = "my-plugin/src/main/scala")
  )
```

This links to `<javadocSiteUrl>/build/my-plugin` and to
`<javadocSourceUrl>/tree/<ref>/my-plugin/src/main/scala` in the GitHub URL layout. `<ref>` is
`v<version>` for a release and `main` for a snapshot.

## Link settings

| Setting            | Default               | Used for                       |
| ------------------ | --------------------- | ------------------------------ |
| `javadocSiteUrl`   | `homepage`            | The guides (website) link      |
| `javadocSourceUrl` | `scmInfo` `browseUrl` | The source code link           |

Set them when the defaults point elsewhere, for example when `homepage` is the repository instead
of the website:

```scala
ThisBuild / javadocSiteUrl := "https://example.org/my-library/"
```

When a setting and its default are both unset, the page leaves out that link.
