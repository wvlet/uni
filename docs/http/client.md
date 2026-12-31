# HTTP client

`Http.client` sends HTTP requests from the JVM, Scala.js, and Scala Native with
one API. It builds a synchronous client, which returns the response, or an
asynchronous client, which returns an `Rx`. `send` retries transient failures by
default. See [HTTP retry](./retry).

## Creating clients

### Sync client

```scala
import wvlet.uni.http.Http

val client = Http.client.newSyncClient
```

### Async client

```scala
val asyncClient = Http.client.newAsyncClient
```

## Platform backends

| Platform | Sync (`newSyncClient`) | Async (`newAsyncClient`) | Underlying transport |
|----------|------------------------|--------------------------|----------------------|
| **JVM** | `JavaHttpChannel` | `JavaHttpAsyncChannel` | `java.net.http.HttpClient` (Java 11+) |
| **Scala.js** | `NodeSyncHttpChannel` *(Node.js only)* | `FetchChannel` | Fetch API (browser + Node), Node `worker_threads` for sync |
| **Scala Native** | `CurlChannel` | `CurlAsyncChannel` | libcurl |

- Browsers have no synchronous HTTP. In a browser, `newSyncClient` throws
  `NotImplementedError`. Use `newAsyncClient` there, and use it everywhere when
  the same code must run on every platform.
- Scala Native needs libcurl. See
  [Linking libcurl on Scala Native](#linking-libcurl-on-scala-native).
- On Scala Native, each `send` of the async client blocks the thread that runs
  it. `sendStreaming` and `sendSSE` run on the blocking scheduler.

To plug in a custom transport, such as a test double or another HTTP library,
set a channel factory:

```scala
import wvlet.uni.http.Http

Http.setDefaultChannelFactory(myChannelFactory)
```

## Linking libcurl on Scala Native

You need libcurl only when your binary uses the HTTP client. A Native project
that uses only, for example, `LogSupport` links without libcurl. Install libcurl
as a shared library, and Scala Native adds `-lcurl` for you.

::: warning libcurl must be dynamically linked
A statically linked libcurl (`libcurl.a`, or vcpkg's `*-windows-static`
triplets) links, but the binary aborts on its first request with
`uni_curl_shim: libcurl symbol 'curl_easy_setopt' not found in this process`.
Use the shared library.
:::

### Installing libcurl

::: code-group

```bash [Debian / Ubuntu]
# The -dev package is what provides the unversioned libcurl.so symlink
# that `-lcurl` resolves against.
sudo apt-get install -y libcurl4-openssl-dev
```

```bash [macOS]
# libcurl ships with the system; nothing to install.
# For a newer version than Apple's:
brew install curl
```

```powershell [Windows]
vcpkg install curl:x64-windows   # or arm64-windows

# Scala Native turns @link("curl") into `curl.lib`, but vcpkg installs the
# import library as `libcurl.lib`, so give the linker the name it looks for.
$root = "$env:VCPKG_INSTALLATION_ROOT\installed\x64-windows"
Copy-Item "$root\lib\libcurl.lib" "$root\lib\curl.lib" -Force

# `lib` is where the linker searches; `bin` is where the built binary finds
# libcurl.dll at runtime.
$env:LIB  = "$root\lib;$env:LIB"
$env:PATH = "$root\bin;$env:PATH"
```

:::

Alpine and other musl images need `curl-dev`. Distroless and `scratch` runtime
images must still carry `libcurl.so` and its TLS dependencies. A statically
linked Scala Native binary does not include libcurl.

## Making requests

### GET request

```scala
import wvlet.uni.http.Request

val response = client.send(Request.get("https://api.example.com/users"))
println(response.status)           // HttpStatus
println(response.contentAsString)  // Response body
```

### POST request

```scala reset
val request = Request
  .post("https://api.example.com/users")
  .withJsonContent("""{"name": "Alice"}""")

val response = client.send(request)
```

### With headers

```scala reset
val request = Request
  .get("https://api.example.com/data")
  .withBearerToken("token123")
  .withAccept("application/json")

val response = client.send(request)
```

### Multipart upload

Use `withMultipart` to upload files and form fields in one
`multipart/form-data` request. The client sets the boundary and the
`Content-Type` header.

```scala reset
import wvlet.uni.http.{Request, MultipartPart, ContentType}

val avatarBytes: Array[Byte] = readBytes("avatar.png")

val request = Request
  .post("https://api.example.com/upload")
  .withMultipart(Seq(
    MultipartPart.field("name", "alice"),
    MultipartPart.file("avatar", "avatar.png", avatarBytes, ContentType.ImagePng)
  ))

val response = client.send(request)
```

`MultipartPart.file` defaults to `application/octet-stream` when you give no
content type. The client holds all parts in memory, so use multipart for form
fields and files of a few MB. Large or resumable uploads, such as S3 multipart,
use other protocols. For per-part headers, build `MultipartPart.FilePart`
directly. For a fixed boundary, use `Multipart.builder()`.

## Content types and headers

`ContentType` has constants for common media types:

```scala
import wvlet.uni.http.ContentType

ContentType.ApplicationJson   // "application/json"
ContentType.ApplicationPdf    // "application/pdf"
ContentType.ApplicationOctetStream
ContentType.ImagePng          // "image/png"
ContentType.TextPlain
ContentType.TextEventStream    // "text/event-stream" (SSE)

ContentType("application/vnd.api+json")  // any custom type
```

`HttpMultiMap` is the case-insensitive, multi-valued map for headers and form
fields. Adding a pair returns a new map:

```scala
import wvlet.uni.http.HttpMultiMap

val headers = HttpMultiMap("Accept" -> "application/json")
val more    = headers + ("X-Request-Id" -> "abc123")
```

## Response handling

```scala reset
val response = client.send(request)

// Status
response.isSuccessful        // true for 2xx
response.statusCode          // 200, 201, etc.

// Headers
response.header("Content-Type")  // Option[String]

// Body
response.contentAsString     // Option[String]
response.contentAsBytes      // Option[Array[Byte]]
```

## Async requests

```scala reset
val asyncClient = Http.client.newAsyncClient

asyncClient
  .send(Request.get("https://api.example.com/data"))
  .map { response =>
    response.contentAsString
  }
  .subscribe { content =>
    println(content)
  }
```

## Streaming responses

Stream a large response as byte chunks:

```scala
asyncClient
  .sendStreaming(Request.get("https://example.com/large-file"))
  .subscribe { chunk =>
    processChunk(chunk)
  }
```

To read the status and headers first, pass a function. A status other than 2xx then fails the `Rx`
with an `HttpException` that carries the response:

```scala
asyncClient
  .sendStreaming(
    Request.get("https://example.com/large-file"),
    response => println(s"Receiving ${response.contentType}")
  )
  .subscribe { chunk =>
    processChunk(chunk)
  }
```

## Client configuration

```scala reset
val client = Http.client
  .withConnectTimeoutMillis(5000)   // 5 seconds
  .withReadTimeoutMillis(30000)     // 30 seconds
  .withMaxRetry(3)                  // attempts, the first one included
  .newSyncClient
```

A timeout of 0 means no limit, except that connecting on Scala Native then ends after the 300 seconds
of curl. What the read timeout covers depends on the client:

| Client | Read timeout covers |
|--------|---------------------|
| JVM, and async on Scala.js | The wait for the status and headers. The body may take longer |
| Scala Native, and sync on Node.js | The whole call. A streamed response has no limit on Scala Native |

Scala.js can't time connecting by itself, so the read timeout includes it, and the connect timeout
applies only when the read timeout is 0. To limit a whole call on every platform, use
[`timeout`](../rx/operators#timeout) on the `Rx`.

A read timeout fails with an `HttpException` whose `errorCode` is `HttpErrorCode.ReadTimeout`. The
client [retries](./retry#retryable-conditions) it only for GET, HEAD, PUT, and DELETE.

To turn retries off, use `noRetry`:

```scala
val clientNoRetry = Http.client.noRetry.newSyncClient
```

See [Retry](./retry) for the backoff settings.

## Redirects

`send`, `sendStreaming`, and `sendSSE` follow 301, 302, 303, 307, and 308
responses, up to 10 times. A POST
answered with 301 or 302, and any method but GET or HEAD answered with 303,
is sent again as a GET without its body.

A redirect to another origin drops the headers that carry credentials:
`Authorization`, `Cookie`, `Proxy-Authorization`, `x-api-key`,
`x-goog-api-key`, and `x-amz-security-token`. An async request filter runs again
for each redirect, so a filter that adds a credential must check the origin of
the request.

```scala reset
val client = Http.client
  .withMaxRedirects(3)
  .newSyncClient
```

With `noFollowRedirects`, `send` returns the redirect response, and you read
its `Location` with `response.location`. `sendSSE`, and `sendStreaming` with an
`onResponse` callback, fail with an `HttpException` that carries it.

### Redirects in a browser

A browser hides redirect responses from the page and can only follow them
itself, up to 20 times. The client lets it do so by default:

- A page can't lower the browser's limit. After `withMaxRedirects` with less
  than 20, or with `noFollowRedirects`, a redirect fails with an
  `HttpException`.
- The browser drops the `Authorization` header when a redirect leaves the
  origin. This needs Chrome 119, Firefox 111, or Safari 16.1. Older versions
  send the header to the other origin.
- A browser doesn't drop `x-api-key`, `x-goog-api-key`, or
  `x-amz-security-token`. When a request carries one of them, any redirect fails
  with an `HttpException`, even one within the origin.
- The async request filter runs once, and telemetry doesn't count the
  redirects.
- The CORS rules of the browser apply to every redirect.

## Error handling

`send` returns 2xx responses, `304 Not Modified`, and redirects it doesn't
follow. It throws for any other status:

- A non-retryable status (most 4xx) throws `HttpException`.
- A retryable status, such as 5xx, 408, or 429, is retried. The client then
  throws `HttpMaxRetryException`, which is not a subclass of `HttpException`.
  The client throws it with `noRetry` too.

Both exceptions carry the response, including its body:

```scala
import wvlet.uni.http.{HttpException, HttpMaxRetryException}

try
  client.send(request)
catch
  case e: HttpException =>
    println(s"HTTP error: ${e.statusCode}, body: ${e.response.flatMap(_.contentAsString)}")
  case e: HttpMaxRetryException =>
    println(s"Gave up after retries: ${e.response.status}")
```

## Example: REST client

Create a client once, reuse it, and call `close()` when you are done:

```scala
import wvlet.uni.weaver.Weaver

case class User(id: String, name: String) derives Weaver

class ApiClient(baseUrl: String):
  private val client = Http.client.newSyncClient

  def getUser(id: String): User =
    // send throws HttpException for a 4xx such as 404
    val response = client.send(
      Request.get(s"${baseUrl}/users/${id}")
    )
    Weaver.fromJson[User](response.contentAsString.getOrElse("{}"))

  def createUser(user: User): User =
    val response = client.send(
      Request
        .post(s"${baseUrl}/users")
        .withJsonContent(Weaver.toJson(user))
    )
    Weaver.fromJson[User](response.contentAsString.getOrElse("{}"))

  def close(): Unit = client.close()
```
