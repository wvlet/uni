# OpenAPI

Generate an [OpenAPI 3.0.3](https://spec.openapis.org/oas/v3.0.3) document from the `@Endpoint` routes of a [Router](./router.md).

## From code

```scala
import wvlet.uni.http.{HttpMethod, Request}
import wvlet.uni.http.openapi.{OpenAPI, OpenAPIConfig}
import wvlet.uni.http.router.{Endpoint, Router}

class UserApi:
  @Endpoint(HttpMethod.GET, "/v1/users/:id", description = "Get a user by id")
  def getUser(id: String, verbose: Boolean = false): User = ???

  @Endpoint(HttpMethod.POST, "/v1/users")
  def createUser(request: CreateUserRequest, httpRequest: Request): User = ???

val yaml: String = OpenAPI
  .of(
    Router.of[UserApi],
    OpenAPIConfig()
      .withTitle("User API")
      .withVersion("1.0.0")
      .withSchemaPackagePrefix("com.example.api.")
  )
  .toYAML
```

`OpenAPI.of(Seq(router1, router2), config)` combines several routers. `.toJSON` renders JSON instead of YAML. Both work on the JVM, Scala.js, and Scala Native.

| `OpenAPIConfig` | Default | Meaning |
|---|---|---|
| `withTitle`, `withVersion` | `API`, `0.0.1` | `info.title` and `info.version` |
| `withSchemaPackagePrefix(p)`, `noSchemaPackagePrefix()` | none | Strip `p` from schema names, so `com.example.api.model.User` becomes `model.User`. Other types use their simple name |
| `withErrorResponses(codes*)` | `400, 500` | Error responses every operation refers to, defined once in `components/responses` |

## Mapping

- **Paths:** `/v1/users/:id` becomes `/v1/users/{id}`.
- **Operations.** `operationId` and `summary` are the method name, so method names must be unique across the routers. A duplicate throws `IllegalArgumentException`. `description` comes from `@Endpoint(description = ...)` or the method's `@description` (`wvlet.uni.surface.description`). `tags` is the controller's simple name.
- **Parameters** follow the router's [request body rules](./server.md#request-body):
  - Path parameters are `in: path`.
  - A parameter that takes the whole body becomes the `requestBody`, and the primitives next to it are `in: query`.
  - Otherwise, for POST, PUT, and PATCH, the body is an object with one property per parameter. For other methods, primitives are `in: query`, and object parameters form the body object.
  - `Request` and `RequestAttributes` parameters are not part of the API.
  - A parameter is required unless it has a default value, is an `Option`, or is a collection or map without `@required`.
- **Content types.** Request bodies list `application/json` and `application/x-msgpack`. Responses never list `application/x-msgpack`.
- **Responses.** `200` has the return type's schema, with `Rx[A]` and `Option[A]` unwrapped. An `Option` also lists `204`. `String` is `text/plain`, `Array[Byte]` is `application/octet-stream`, `Unit` is `204`, and a `Response` return has no schema.
- **Schemas.** Case classes become `$ref`s into `components/schemas`. Two types with the same schema name, such as `a.User` and `b.User` without a package prefix, fail generation with `IllegalArgumentException`. `Seq`, `Set`, and `Array` are arrays, `Map[String, A]` is an object with `additionalProperties`, and enums are strings, or a `oneOf` of tagged objects when a case has parameters. Fields carry their `@description` and their default when it is a number, `Boolean`, `Char`, or `String`.

## With sbt-uni

The `uniOpenAPI` task writes the document from the build, with the Uni version that your app depends on.

```scala sbt
// project/plugins.sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
addSbtPlugin("org.wvlet.uni" % "sbt-uni" % "__UNI_VERSION__")

// build.sbt
lazy val server = project
  .enablePlugins(UniPlugin)
  .settings(
    // Scala object members that return a Router
    uniOpenAPIRouters             := Seq("com.example.api.Routes.router"),
    uniOpenAPITitle               := "Example API",          // default: project name
    uniOpenAPIVersion             := version.value,          // default
    uniOpenAPISchemaPackagePrefix := Some("com.example.api."),
    uniOpenAPIErrorResponses      := Seq(400, 500, 503),     // default: Seq(400, 500)
    uniOpenAPIFormat              := "yaml",                 // or "json"
    uniOpenAPITargetDir           := baseDirectory.value / "doc" // default: target.value / "openapi"
  )
```

```scala
package com.example.api

import wvlet.uni.http.router.Router

object Routes:
  val router: Router = Router.of[UserApi].andThen(Router.of[AdminApi])
```

Run `sbt server/uniOpenAPI` to write `doc/openapi.yaml`. `sbt server/package` also regenerates it. With no `uniOpenAPIRouters`, the task does nothing. A router spec can also name an object that is itself a `Router`.
