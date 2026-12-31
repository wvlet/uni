# Router

`Router` reads the `@Endpoint` methods of controller classes at compile time and sends each request to the matching method. Serve a router with `RouterHandler` on the [REST server](./server).

## Router builder

### Creating a router

Use `Router.of[T]` to extract routes from a controller class:

```scala
import wvlet.uni.http.HttpMethod
import wvlet.uni.http.router.{Endpoint, Router}

class UserController:
  @Endpoint(HttpMethod.GET, "/users")
  def listUsers(): String = "[]"

  @Endpoint(HttpMethod.GET, "/users/:id")
  def getUser(id: String): String = s"""{"id":"${id}"}"""

val router = Router.of[UserController]

// Check extracted routes
println(router.routeSummary)
// Router:
//   GET /users -> listUsers
//   GET /users/:id -> getUser
```

### Combining routers

Use `andThen` to combine multiple routers:

```scala reset
class UserController:
  @Endpoint(HttpMethod.GET, "/users")
  def listUsers(): String = "[]"

class ItemController:
  @Endpoint(HttpMethod.GET, "/items")
  def listItems(): String = "[]"

class HealthController:
  @Endpoint(HttpMethod.GET, "/health")
  def health(): String = "ok"

val router = Router.of[HealthController]
  .andThen(Router.of[UserController])
  .andThen(Router.of[ItemController])
```

Routes are matched in the order they are added.

## Controller provider

A `ControllerProvider` creates the controller instances.

### SimpleControllerProvider

The default provider creates one instance of each controller and reuses it:

```scala reset
import wvlet.uni.http.router.SimpleControllerProvider
import wvlet.uni.http.router.RouterHandler

val router = Router.of[UserController]
val handler = RouterHandler(router)  // Uses SimpleControllerProvider

// Equivalent to:
val handler2 = RouterHandler(router, SimpleControllerProvider())
```

Controllers must have a no-argument constructor.

### MapControllerProvider

Use `MapControllerProvider` for instances that you create, for example in tests or with object wiring:

```scala reset
import wvlet.uni.http.router.MapControllerProvider

class UserController(userService: UserService):
  @Endpoint(HttpMethod.GET, "/users")
  def listUsers(): Seq[User] = userService.findAll()

// Create controller with dependencies
val userService = UserService()
val controller = UserController(userService)

// Register pre-created instance
val provider = MapControllerProvider(controller)
val handler = RouterHandler(router, provider)
```

For several controllers:

```scala reset
val provider = MapControllerProvider(
  UserController(userService),
  ItemController(itemService),
  HealthController()
)
```

### Custom provider

Implement `ControllerProvider` to create instances another way:

```scala
import wvlet.uni.http.router.ControllerProvider
import wvlet.uni.surface.Surface

class ContainerControllerProvider(container: Container) extends ControllerProvider:
  override def get(surface: Surface): Any =
    container.getInstance(surface.rawType)

  override def getFilter(surface: Surface): Any =
    container.getInstance(surface.rawType)
```

## Route matching

### Match order

The router tries routes in the order that you add them:

```scala reset
val router = Router.of[SpecificController]  // Matched first
  .andThen(Router.of[GeneralController])    // Matched second
```

Add specific routes before general ones.

### Path matching

A route matches when all of these hold:
1. HTTP method matches exactly
2. Number of path segments matches
3. Each segment matches (literal or parameter)

```scala
// Route: GET /users/:id
// Matches: GET /users/123      -> id = "123"
// Matches: GET /users/alice    -> id = "alice"
// No match: GET /users/123/posts  (different segment count)
// No match: POST /users/123       (different method)
```

## Router with filters

Add filters that apply to the routes of a router:

```scala reset
import wvlet.uni.http.{Request, Response, RxHttpFilter, RxHttpHandler}
import wvlet.uni.rx.Rx

class AuthFilter extends RxHttpFilter:
  def apply(request: Request, next: RxHttpHandler): Rx[Response] =
    if isAuthenticated(request) then
      next.handle(request)
    else
      Rx.single(Response.unauthorized)

val router = Router
  .filter[AuthFilter]
  .andThen(Router.of[ProtectedController])
```

The same `ControllerProvider` that creates controllers creates the filter.

A filter applies only to the routes it wraps, so you can combine public and protected routes and nest filters. Nested filters run from the outer to the inner filter on the request:

```scala reset
val router = Router
  .of[PublicController] // no filter
  .andThen(
    Router
      .filter[AuthFilter] // runs first for /protected and /inference
      .andThen(
        Router
          .of[ProtectedController]
          .andThen(Router.filter[VersionFilter].andThen(Router.of[InferenceController]))
      )
  )
```

Filters shared by every route also run for requests that match no route. Other filters run after the router matches their route. A filter's exception reaches the outer filters as a failed `Rx`.

## RouterHandler

`RouterHandler` (`wvlet.uni.http.router`) turns a router into a handler that `Http.server` serves on every platform:

```scala reset
import wvlet.uni.http.Http
import wvlet.uni.http.router.RouterHandler

val router = Router.of[MyController]
val handler = RouterHandler(router)

Http
  .server
  .withPort(8080)
  .withRxHandler(handler)
  .start()
```

To pass a custom provider, use `RouterHandler(router, myControllerProvider)`.

### With pre-registered controllers

```scala reset
val handler = RouterHandler.withControllers(
  router,
  controller1,
  controller2
)
```

## Request mapping

The router binds request data to method parameters in this order:

1. The `Request` object or its `RequestAttributes`, for a parameter of that type.
2. Path parameters, from the URL path (`:id`).
3. Query parameters, from the URL query string.
4. The request body.
5. Default values of the method parameters.

```scala
import wvlet.uni.http.{Request, Response}

@Endpoint(HttpMethod.GET, "/search/:category")
def search(
    category: String,        // From path: /search/books
    query: String,           // From query: ?query=scala
    limit: Int = 10,         // From query or default
    request: Request         // The full request
): Response = ???
```

Request: `GET /search/books?query=scala&limit=20`
- `category` = "books"
- `query` = "scala"
- `limit` = 20
- `request` = full Request object

For parameters read from the request body, see [Request body](./server#request-body).
