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
// Object wiring is type-safe
val design = Design.newDesign
  .bindImpl[UserRepository, PostgresUserRepository]

// Surface provides compile-time type reflection
val surface = Surface.of[User]
```

## Composable design

Small, focused utilities that combine well:

```scala
// Combine retry with HTTP client
val response = Retry
  .withBackOff(maxRetry = 3)
  .run {
    httpClient.send(request)
  }

// Combine Rx with resource management
Rx.interval(1, TimeUnit.SECONDS)
  .take(10)
  .map(i => fetchData(i))
  .subscribe(println)
```

## Lifecycle management

Design sessions start and close resources:

```scala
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
// Transform with pattern matching
json.transform {
  case Success(value) => processValue(value)
  case Failure(error) => handleError(error)
}

// Functional error handling
Rx.single(riskyOperation())
  .recover { case e: NetworkError => fallbackValue }
  .subscribe(handleResult)
```

## Configuration classes

Config classes use a `withXXX` pattern for immutable updates:

```scala
val config = HttpClientConfig()
  .withConnectTimeout(5000)
  .withReadTimeout(30000)
  .withMaxRetries(3)
```

Optional fields support `noXXX` methods:

```scala
val config = HttpClientConfig()
  .noRetry          // Disable retry
  .noLogging        // Disable request logging
```

## No Try[A] return types

Instead of returning `Try[A]`, Uni uses:

- Direct exceptions for programming errors
- `Either[Error, A]` for expected failures
- `Rx[A]` for async operations with error handling

Error handling stays explicit, and results are not wrapped.
