# Installation

## Requirements

- JDK 24 or later on the JVM. Uni is built and tested on JDK 25, the latest LTS release,
  so prefer it for new projects ([why](./principles#latest-lts-jdk)).
- Scala 3.9 (LTS) or later. Uni's artifacts are compiled with Scala 3.9, and
  older compilers cannot read their TASTy.
- sbt 1.9+ or sbt 2.x

## Adding dependencies

Add the wvlet Maven repository and Uni to your `build.sbt`:

```scala
// Every Uni release is published here (see "The wvlet Maven Repository" below)
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"

// Core utilities (object wiring, logging, JSON, HTTP, Rx, etc.)
libraryDependencies += "org.wvlet.uni" %% "uni" % "__UNI_VERSION__"
```

### HTTP server

`uni` includes an HTTP server on every platform: a built-in server on the JVM
and Scala Native, and Node.js `http` on Scala.js. The annotation
router and RPC handlers are in `uni` too, so no extra module is needed.

On the JVM, you can serve the same code on Netty, for Netty's tuning options.
Add the Netty module, which depends on `uni`:

```scala
// Optional: serve Http.server on Netty (JVM only)
libraryDependencies += "org.wvlet.uni" %% "uni-netty" % "__UNI_VERSION__"
```

See the [REST Server guide](../http/server.md) for usage.

### Testing framework

Add [UniTest](../unitest/index.md) as a test dependency and register its
test framework:

```scala
libraryDependencies += "org.wvlet.uni" %% "uni-test" % "__UNI_VERSION__" % Test
testFrameworks += new TestFramework("wvlet.uni.test.Framework")
```

## Cross-platform projects

For Scala.js or Scala Native projects on sbt 1.x, use `%%%`:

```scala
// Scala.js / Scala Native (sbt 1.x)
libraryDependencies += "org.wvlet.uni" %%% "uni" % "__UNI_VERSION__"
libraryDependencies += "org.wvlet.uni" %%% "uni-test" % "__UNI_VERSION__" % Test
```

On sbt 2.x, `%%` resolves the platform-specific artifact for all
platforms, so `%%%` is not needed.

::: tip System libraries on Scala Native
A Scala Native binary needs libcurl when it uses the HTTP client, and zlib when
it uses gzip, file logging, the HTTP server, or Parquet and table files. See
[Linking libcurl on Scala Native](../http/client.md#linking-libcurl-on-scala-native).
:::

## The wvlet Maven repository

Every Uni release is published to the wvlet Maven repository,
`https://repo.wvlet.org/maven2`, and the versions on this site are the
newest ones there. Only some releases are copied to Maven Central. The newest
one there is `__UNI_CENTRAL_VERSION__`. Both repositories have the same files
and signatures under the same coordinates.

Every release stays available for at least 30 days, and usually 60. The last
release of each milestone (such as the last `2026.3.x`) and every release on
Maven Central stay for good. A release on Maven Central may be removed from the
wvlet repository, so keep Maven Central in your build too. If your project needs
another older release to stay, [open an issue](https://github.com/wvlet/uni/issues).

Add the repository to your build:

```scala
// build.sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"

// project/plugins.sbt, for Uni's sbt plugins
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
```

```scala
// scala-cli
//> using repository https://repo.wvlet.org/maven2
```

```scala
// Mill (build.mill)
def repositories = super.repositories() ++ Seq("https://repo.wvlet.org/maven2")
```

```kotlin
// Gradle (build.gradle.kts)
repositories {
    mavenCentral()
    maven("https://repo.wvlet.org/maven2")
}
```

To use only Maven Central, pin a version that is on Central
(`__UNI_CENTRAL_VERSION__` or older) and remove the resolver. That version lacks
the features of newer releases.

::: tip Publishing a library that depends on Uni
If your library is published to Maven Central, depend on a Uni version
that is on Maven Central (`__UNI_CENTRAL_VERSION__` or older) and don't
add the wvlet resolver to its build. Your users then need no extra
resolver for Uni.
:::

## Imports

Common imports for getting started:

```scala
// Object wiring
import wvlet.uni.design.Design

// Logging
import wvlet.uni.log.{LogSupport, Logger, LogLevel}

// JSON
import wvlet.uni.json.JSON

// HTTP
import wvlet.uni.http.{Http, HttpRequest, HttpResponse}

// Reactive streams
import wvlet.uni.rx.Rx

// Control flow
import wvlet.uni.control.{Retry, CircuitBreaker, Resource}
```

## Verifying the installation

Create a small program:

```scala
import wvlet.uni.log.LogSupport

object Main extends App with LogSupport:
  info("uni is working!")
```

Run with:

```bash
sbt run
```

The log output shows your message.

## IDE support

Uni uses standard Scala 3 features, so it works in the usual Scala editors:

- IntelliJ IDEA with the Scala plugin
- VS Code with Metals
- Neovim with Metals
