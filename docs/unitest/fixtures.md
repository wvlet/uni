---
description: "Wire UniTest suites with Design: test arguments, lifecycle hooks, reusable fixture traits, and resources opened for each test."
---

# Fixtures & Lifecycle

This page shows how tests get the objects they need, and when UniTest opens and closes
them. For a first example with `AutoCloseable` resources, see
[Open and close resources](./#_5-open-and-close-resources) in the Quick Start.

## Design integration

A test whose body takes typed parameters gets them from the suite's
[Design](../core/design). Add bindings with `addDesign`, and list what the test needs
as the parameters of its body:

```scala
import wvlet.uni.test.*

class UserServiceTest extends UniTest:
  addDesign(
    _.bindImpl[UserRepository, InMemoryUserRepository]
      .bindImpl[UserService, UserServiceImpl]
  )

  test("create user") { (service: UserService) =>
    val user = service.createUser("Alice")
    user.name shouldBe "Alice"
  }

  test("find user") { (service: UserService, repo: UserRepository) =>
    service.createUser("Bob")
    repo.findByName("Bob") shouldBe defined
  }
```

- Objects bound with `addDesign` are built once and shared by the tests of the
  suite. They close after `afterAll`.
- Objects bound with `addTestDesign`, and objects that are not bound at all, are
  built for each test. They close after `after`, once a returned `Future` or `Rx`
  completes.
- Objects close in reverse creation order, through `AutoCloseable` or `onShutdown`.
- A test can take `(session: Session)` to get the Design session itself.
- A body without parameters is a plain test and builds no objects.

## Lifecycle hooks

Override these protected hooks to run code around tests:

| Hook | Runs | If it throws |
|------|------|--------------|
| `beforeAll` | Once, before the first test | The suite fails and no test runs. `afterAll` still runs |
| `afterAll` | Once, after the last test, also after a failed `beforeAll` | Reported as a suite error |
| `before` | Before each test, including each nested test | The test fails and its body does not run. `after` still runs |
| `after` | After each test, once its `Future` or `Rx` result completes, also when the test or `before` fails | The test fails, unless it already failed |

```scala
class CacheTest extends UniTest:
  private val cache = scala.collection.mutable.Map.empty[String, Int]

  override protected def after: Unit = cache.clear()

  test("put") {
    cache("a") = 1
    cache.size shouldBe 1
  }

  test("starts empty") {
    cache.isEmpty shouldBe true
  }
```

Tests in a suite run one at a time, in the order they are registered. Nested
tests run after the tests already registered, and only when their parent did not fail.
Each nested test gets its own `before` and `after`.

The hooks are synchronous. To open and close servers or clients, bind them in a
Design instead, as [Reusable Fixtures](#reusable-fixtures) shows.

## Reusable fixtures

A fixture is a trait that binds resources such as a server, a client, or a temp
directory, so that many suites can mix it in. Each fixture calls `addDesign` or
`addTestDesign` from its body. The calls compose in trait initialization order,
and a later binding of the same type wins:

```scala
import wvlet.uni.test.*
import wvlet.uni.http.{Http, HttpHandler, HttpServer, HttpSyncClient, Request, Response}

// Starts a server on a free port for the HttpHandler that each suite binds
trait HttpServerFixture extends UniTest:
  addDesign(
    _.bindProvider[HttpHandler, HttpServer](handler =>
      Http.server.withPort(0).withHandler(handler).start()
    )
  )

// Depends on the server, so the session closes the client before it stops the server
trait HttpClientFixture extends HttpServerFixture:
  addDesign(
    _.bindProvider[HttpServer, HttpSyncClient](server =>
      Http.client.withBaseUri(s"http://localhost:${server.localPort}").newSyncClient
    )
  )

class GreetingApiTest extends HttpClientFixture:
  addDesign(_.bindInstance[HttpHandler](request => Response.ok(s"hello ${request.path}")))

  test("GET /ping") { (client: HttpSyncClient) =>
    client.send(Request.get("/ping")).contentAsString shouldBe Some("hello /ping")
  }

  test("the client is shared by the tests of the suite") { (client: HttpSyncClient) =>
    client.send(Request.get("/again")).contentAsString shouldBe Some("hello /again")
  }
```

- Objects close in reverse creation order, so a client closes before the server
  it depends on. If one `close()` throws, UniTest still closes the rest and
  reports the error.
- An object that fails to build fails the test that needs it. UniTest still
  closes the objects already built.
- Call `addDesign` and `addTestDesign` from the body of the test class or a
  fixture trait. A call made while the tests run throws an exception.

### Per-test resources

Bind what each test needs fresh with `addTestDesign`:

```scala
import java.nio.file.{Files, LinkOption, Path}

class TempDir extends AutoCloseable:
  val path: Path = Files.createTempDirectory("test")

  override def close(): Unit = deleteRecursively(path)

  private def deleteRecursively(p: Path): Unit =
    // Do not follow symlinks out of the temp directory
    if Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) then
      val children = Files.list(p)
      try
        children.forEach(deleteRecursively)
      finally
        children.close()
    Files.deleteIfExists(p)

trait TempDirFixture extends UniTest:
  addTestDesign(_.bindSingleton[TempDir])
```

- A test's objects stay open until its `Future` or `Rx` completes. A loan helper
  such as `withTempDir { dir => ... }` closes them when the body returns, which is
  too early for a body that returns a `Future`.
- Each nested test that takes arguments gets its own objects. Take the arguments
  in the nested test instead of capturing the parent's.

### Combining fixtures

Mix fixtures with `extends A with B`. UniTest adds the bindings in trait
initialization order. A trait's bindings come after those of the traits it
extends, and the bindings of `B` come after those of `A`.

```scala
class UploadApiTest extends HttpClientFixture with TempDirFixture:
  addDesign(_.bindInstance[HttpHandler](request => Response.ok(s"uploaded ${request.path}")))

  test("upload a file") { (client: HttpSyncClient, dir: TempDir) =>
    val file = Files.writeString(dir.path.resolve("a.txt"), "hello")
    // ... send it with `client`
  }
```

### Hooks in fixtures

When a fixture overrides a lifecycle hook, call `super`, so that the hooks of the
other fixtures still run:

```scala
trait AuditFixture extends UniTest:
  override protected def afterAll: Unit =
    try info("suite finished")
    finally super.afterAll
```
