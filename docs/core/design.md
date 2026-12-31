# Design

`Design` wires objects at runtime. You declare how to build each type, and Uni builds the objects, passes them to constructors, and runs their start and shutdown hooks. Use it to assemble an application or a test from replaceable parts.

- A `Design` is an immutable set of bindings from types to implementations or instances.
- A `Session` builds objects from a `Design`, holds the singletons, and runs their lifecycle hooks.

Classes receive their dependencies as constructor parameters, so they don't depend on `Design` itself.

## Quick start

### Step 1: Define classes with dependencies

```scala
import wvlet.uni.design.Design

case class AppConfig(appName: String)

class MyApp(private val config: AppConfig):
  def greet(): String = s"Hello from ${config.appName}!"
```

### Step 2: Create a design

```scala
val design = Design.newDesign
  .bindInstance[AppConfig](AppConfig("My Application"))
```

### Step 3: Build and use

```scala
design.build[MyApp] { app =>
  println(app.greet())  // Prints: Hello from My Application!
}
// Session automatically starts and shuts down
```

## Design

A `Design` holds bindings and their lifecycle hooks:

```scala reset
import wvlet.uni.design.Design

val design: Design =
  Design.newDesign
    .bindImpl[A, AImpl]                           // Bind A to AImpl (singleton)
    .bindInstance[B](B(1))                        // Bind to a specific instance
    .bindSingleton[S]                             // Bind S as a singleton
    .bindEagerSingleton[ES]                       // Eagerly initialized singleton
    .bindProvider { (d1: D1, d2: D2) =>           // Provider with up to 5 dependencies
      P(d1, d2)
    }
```

### Binding summary

| Method | Description |
|--------|-------------|
| `bindImpl[A, AImpl]` | Bind interface `A` to implementation `AImpl` (singleton) |
| `bindInstance[A](obj)` | Bind to a specific pre-created instance |
| `bindSingleton[A]` | Bind `A` as a singleton that is built on first use |
| `bindEagerSingleton[A]` | Bind `A` as a singleton that is built when the session starts |
| `bindProvider { (d1: D1) => A(d1) }` | Bind using a factory function with dependencies |

## Lifecycle management

### Lifecycle hooks

```scala reset
val design = Design.newDesign
  .bindSingleton[DatabasePool]
  .onInit { pool =>
    // Called when the object is first created
    pool.initialize()
  }
  .onStart { pool =>
    // Called when the session starts
    pool.connect()
  }
  .onShutdown { pool =>
    // Called when the session shuts down
    pool.close()
  }
```

### Lifecycle order

The hooks run in this order:

1. `onInit` and `onInject` run when the object is created, in the order you declare them.
2. `onStart` runs when the session starts. For an object created after that, it runs right away.
3. `afterStart` runs after all `onStart` hooks complete.
4. `beforeShutdown` runs before the shutdown begins.
5. `onShutdown` runs when the session shuts down. The objects created last shut down first.

### AutoCloseable support

The session closes objects that implement `AutoCloseable` when it shuts down:

```scala
class MyDB(name: String) extends AutoCloseable:
  private val conn = openConnection(name)  // Your connection logic
  override def close(): Unit = conn.close()

// MyDB.close() called automatically when session ends
val dbDesign = Design.newDesign
  .bindProvider { (config: AppConfig) => MyDB(config.appName) }
```

An `onShutdown` hook replaces this call, so close the object in the hook.

## Session management

A session holds singleton instances and runs their lifecycle hooks.

### Automatic session management

Use `build` to start a session, use the object, and shut the session down:

```scala
design.build[App] { app =>
  // Session started, app is ready to use
  app.run()
}
// Session automatically shuts down here
```

### Manual session control

To start and shut down the session yourself, call `newSession`:

```scala
val session = design.newSession
try
  session.start
  val app = session.build[App]
  app.run()
finally
  session.shutdown
```

### Return values

To return a value from the session scope, call `run`:

```scala
val result: Int = design.run { (service: ComputeService) =>
  service.calculate()
}
```

### Accessing the session

To add objects that you create at runtime to the session lifecycle, take the `Session` as a constructor parameter:

```scala
import wvlet.uni.design.Session

class MyApp(session: Session):
  def openDB(name: String): MyDB =
    val db = MyDB(name)
    session.register(db)  // Register for lifecycle management
    db
```

### Child sessions

To give objects a lifecycle per request, create a child session:

```scala
import wvlet.uni.design.Session

class MyServer(session: Session):
  def handleRequest() =
    val requestDesign = Design.newDesign
      .bindSingleton[RequestContext]

    session.withChildSession(requestDesign) { childSession =>
      val ctx = childSession.build[RequestContext]
      // RequestContext is scoped to this request
      processRequest(ctx)
    }
    // RequestContext is cleaned up here
```

Where a type is bound decides which session builds it:

- A type bound in the child design is built in the child. The child closes it when the child shuts down.
- A type bound in a parent design is shared through the parent. Its dependencies come from the parent session too.
- A type not bound anywhere is built in the child, unless the parent has already built it. The child then shares the instance of the parent.

## Design composition

Combine designs with `+`:

```scala
val loggingDesign = Design.newDesign
  .bindImpl[Logger, ConsoleLogger]

val databaseDesign = Design.newDesign
  .bindImpl[DatabaseService, PostgresDatabase]

val serviceDesign = Design.newDesign
  .bindImpl[UserService, UserServiceImpl]

// Combine all designs
val fullDesign = loggingDesign + databaseDesign + serviceDesign
```

A later binding overrides an earlier one:

```scala
val baseDesign = Design.newDesign
  .bindImpl[Cache, InMemoryCache]

val redisDesign = Design.newDesign
  .bindImpl[Cache, RedisCache]

// RedisCache will be used for Cache
val combined = baseDesign + redisDesign
```

## Production mode

In production mode, the session builds all singletons when it starts:

```scala
design
  .withProductionMode
  .build[App] { app =>
    // All singletons already initialized
    app.run()
  }
```

A missing binding then fails at startup, not on first use.

## Generic type binding

Each type argument makes a distinct binding:

```scala
// These are distinct bindings
design
  .bindInstance[Seq[Int]](Seq(1, 2, 3))
  .bindInstance[Seq[String]](Seq("a", "b", "c"))
  .bindInstance[Map[String, Int]](Map("x" -> 1))
```

## Tagged type binding

To bind several instances of the same type, tag the type:

```scala reset
import wvlet.uni.surface.tag.*

// Define tags as traits
trait Production
trait Staging

case class DatabaseConfig(url: String)

// Service that needs both configs
class MigrationService(
  prodDb: DatabaseConfig @@ Production,
  stagingDb: DatabaseConfig @@ Staging
):
  def migrate(): Unit =
    println(s"Migrating from ${stagingDb.url} to ${prodDb.url}")

// Bind different configs with tags
val design = Design.newDesign
  .bindInstance[DatabaseConfig @@ Production](DatabaseConfig("jdbc:prod://..."))
  .bindInstance[DatabaseConfig @@ Staging](DatabaseConfig("jdbc:staging://..."))

design.build[MigrationService] { service =>
  service.migrate()
}
```

## Testing

To test with other implementations, override bindings in a test design:

```scala
// Production design
val prodDesign = Design.newDesign
  .bindImpl[EmailService, SmtpEmailService]
  .bindImpl[UserRepository, PostgresUserRepository]

// Test design - override specific bindings
val testDesign = prodDesign
  .bindImpl[UserRepository, InMemoryUserRepository]

// Use in tests
testDesign.build[UserService] { service =>
  val result = service.createUser("test@example.com")
  result.email shouldBe "test@example.com"
}
```

## Debugging

### Enable debug logging

To log how bindings resolve and objects are created, lower the log level of the package:

```scala
import wvlet.uni.log.{Logger, LogLevel}

Logger("wvlet.uni.design").setLogLevel(LogLevel.DEBUG)
```

### Suppress lifecycle logging

To hide lifecycle log messages, such as in tests, call `noLifeCycleLogging`:

```scala
design
  .noLifeCycleLogging
  .build[App] { app => app.run() }
```

## Type aliases

A type alias in a provider binding resolves to its underlying type at compile time. In
`bindInstance` and constructor parameters, an alias is a binding of its own, apart from the
underlying type. To bind a
distinct value of a common type such as `String`, use a tagged type:

```scala
import wvlet.uni.surface.tag.*

case class Service(value: String)
trait EnvTag

Design.newDesign
  .bindInstance[String @@ EnvTag]("hello")
  .bindProvider { (s: String @@ EnvTag) => Service(s) }
```
