# Design principles

These principles guide the design of Uni's APIs.

## Minimal dependencies

Uni avoids heavy external dependencies. Its few dependencies make it fit:

- Applications with strict dependency requirements
- Libraries that don't want to impose dependencies on users
- Environments where classpath size matters (Scala.js, Native)

## Cross-platform first

Uni's features work on these platforms:

| Platform | Support |
|----------|---------|
| JVM | Full support |
| Scala.js | Browser and Node.js |
| Scala Native | Native binaries |

Platform-specific code is isolated in `.jvm`, `.js`, and `.native` directories.

## Latest LTS JDK

On the JVM, Uni targets the latest LTS release of the JDK, currently **JDK 25**, and
requires **JDK 24** or later. Uni is tested on that LTS release, so it uses what a modern
JDK offers instead of extra dependencies for older ones:

- **Virtual threads.** Blocking code stays simple and still scales. The built-in HTTP server
  runs one virtual thread per connection, with no Netty needed.
- **Foreign memory.** Off-heap buffers larger than 2 GB come from the JDK's own API.

When a new LTS release arrives, Uni moves to it. Scala.js and Scala Native need no JDK at
run time.

## Compile-time safety

Uni uses Scala 3's type system to catch errors at compile time:

```scala
import wvlet.uni.design.Design
import wvlet.uni.surface.Surface

// Object wiring is type-safe
val design = Design.newDesign
  .bindImpl[UserRepository, PostgresUserRepository]

// Surface provides compile-time type reflection
val surface = Surface.of[User]
```

## Composable design

Small, focused utilities that combine well:

```scala
import wvlet.uni.control.Retry
import wvlet.uni.rx.Rx
import java.util.concurrent.TimeUnit

// Combine retry with HTTP client
val response = Retry
  .withBackOff(maxRetry = 3)
  .run {
    httpClient.send(request)
  }

// Fetch data once a second, ten times
Rx.interval(1, TimeUnit.SECONDS)
  .take(10)
  .map(i => fetchData(i))
  .subscribe(println)
```

## Lifecycle management

Design sessions start and close resources:

```scala reset
import wvlet.uni.design.Design

val design = Design.newDesign
  .bindSingleton[DatabasePool]
  .onStart(_.connect())
  .onShutdown(_.close())

design.withSession { session =>
  // DatabasePool is connected
  val pool = session.build[DatabasePool]
  // Use pool...
} // Automatically closed
```

## Functional patterns

Uni follows functional programming patterns:

- Immutable data structures
- Pure functions where possible
- Effect handling with Rx
- Pattern matching over type checks

```scala
import wvlet.uni.rx.Rx
import wvlet.uni.util.Result

// Handle a failure as a value
Result(parseConfig(text)) match
  case Result.Success(config) => start(config)
  case Result.Failure(error)  => reportError(error)

// Handle a failure in a stream
Rx.single(riskyOperation())
  .recover { case e: NetworkError => fallbackValue }
  .subscribe(handleResult)
```

## Configuration classes

Config classes use a `withXXX` pattern for immutable updates:

```scala reset
import wvlet.uni.http.HttpClientConfig

val config = HttpClientConfig()
  .withConnectTimeoutMillis(5000)
  .withReadTimeoutMillis(30000)
  .withMaxRedirects(3)
```

Optional fields support `noXXX` methods:

```scala
val noRetryConfig = config
  .noRetry            // Disable retry
  .noFollowRedirects  // Return 3xx responses as they are
```

## No Try[A] return types

Instead of returning `Try[A]`, Uni uses:

- Direct exceptions for programming errors
- [`Result[A]`](/core/result) for failures that callers must handle as a value
- `Rx[A]` for async operations with error handling

Error handling stays explicit.
