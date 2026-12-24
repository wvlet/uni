/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.auth

import wvlet.uni.http.Http
import wvlet.uni.http.HttpContent
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.HttpException
import wvlet.uni.http.HttpHeader
import wvlet.uni.http.HttpResponse
import wvlet.uni.http.HttpServerSecurity
import wvlet.uni.http.Request
import wvlet.uni.rx.Cancelable
import wvlet.uni.rx.OnCompletion
import wvlet.uni.rx.OnFailure
import wvlet.uni.rx.OnNext
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxRunner
import wvlet.uni.rx.RxScheduler

import java.io.ByteArrayOutputStream
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.util.Failure
import scala.util.Success
import scala.util.Try

/** Verifiers whose keys come from a provider's JWK Set URL */
object Jwks:
  /**
    * A verifier that fetches its keys from `jwksUri`. Set the issuer with `withIssuer` (or call
    * `noIssuerCheck()`) and the audience, as for [[JwtVerifier]]. For a provider with OpenID
    * Connect discovery, use [[Oidc.verifier]] instead.
    *
    * @throws IllegalArgumentException
    *   when `jwksUri` is not HTTPS (plain HTTP is allowed only to a loopback address)
    */
  def verifier(jwksUri: String): JwksVerifier =
    AuthHttp.requireSecure(jwksUri, "jwks_uri")
    JwksVerifier(RemoteKeySet(() => fetchKeySet(jwksUri), RemoteKeySet.Settings()), Jwt.verifier)

  private[auth] def fetchKeySet(jwksUri: String): Rx[RemoteKeySet.Fetched] = AuthHttp
    .getJson(jwksUri, "the JWK Set")
    .map { (body, cacheControl) =>
      RemoteKeySet.Fetched(Jwk.parseKeySet(body), AuthHttp.maxAgeSeconds(cacheControl))
    }

/**
  * Verifies JWTs with keys fetched from an identity provider. Keys are cached and refetched as
  * described in [[RemoteKeySet]]. Copies made with the `with`/`no` methods share the cache, except
  * those that change the cache settings.
  */
final class JwksVerifier private[auth] (
    private[auth] val keySet: RemoteKeySet,
    private[auth] val verifier: JwtVerifier
):
  def withIssuer(issuer: String): JwksVerifier = JwksVerifier(keySet, verifier.withIssuer(issuer))
  def noIssuerCheck(): JwksVerifier            = JwksVerifier(keySet, verifier.noIssuerCheck())
  def withAudience(audiences: String*): JwksVerifier = JwksVerifier(
    keySet,
    verifier.withAudience(audiences*)
  )

  def noAudienceCheck(): JwksVerifier = JwksVerifier(keySet, verifier.noAudienceCheck())
  def withClockSkewSeconds(seconds: Long): JwksVerifier = JwksVerifier(
    keySet,
    verifier.withClockSkewSeconds(seconds)
  )

  def withMaxTokenLength(length: Int): JwksVerifier = JwksVerifier(
    keySet,
    verifier.withMaxTokenLength(length)
  )

  /** The least time between two fetches caused by tokens with an unknown `kid` (default 300) */
  def withMinRefreshIntervalSeconds(seconds: Long): JwksVerifier = JwksVerifier(
    keySet.withSettings(keySet.settings.copy(minRefreshSeconds = seconds)),
    verifier
  )

  /** The current time in epoch milliseconds, for both the claim checks and the key cache */
  def withClock(clock: () => Long): JwksVerifier = JwksVerifier(
    keySet.withSettings(keySet.settings.copy(clock = clock)),
    verifier.withClock(clock)
  )

  /**
    * Verifies `token`, fetching the provider's keys when needed. Fails with a [[JwtException]]: the
    * codes of [[JwtVerifier.verify]], or [[JwtErrorCode.KeyFetchFailed]] when no keys could be
    * fetched.
    */
  def verify(token: String): Rx[Jwt] = Rx
    .single {
      verifier.checkConfigured()
      Jwt.parse(token, verifier.maxTokenLength)
    }
    .flatMap { parsed =>
      keySet.keysFor(parsed).map(keys => verifier.verifyParsed(parsed, keys))
    }

  override def toString: String = s"JwksVerifier(${verifier})"

end JwksVerifier

/**
  * A provider's keys, cached for the response's `Cache-Control: max-age` (clamped to 1 minute to 24
  * hours; 1 hour when absent). A token whose `kid` is not cached causes one refetch, at most once
  * per `minRefreshSeconds`. When a refresh fails, the last keys stay in use for up to
  * `maxStaleSeconds` after they expire. Concurrent callers share one fetch.
  */
private[auth] final class RemoteKeySet(
    val fetch: () => Rx[RemoteKeySet.Fetched],
    val settings: RemoteKeySet.Settings
):
  import RemoteKeySet.*

  private case class Cached(keys: Seq[JwtKey], expiresAt: Long)

  private enum Step:
    case Use(keys: Seq[JwtKey])
    case Fail(e: Throwable)
    case Wait(f: Future[Seq[JwtKey]])
    case Start(p: Promise[Seq[JwtKey]])

  private var cached: Option[Cached]                = None
  private var inFlight: Option[Future[Seq[JwtKey]]] = None
  private var lastFetchAt: Option[Long]             = None
  private var lastError: Option[Throwable]          = None

  def withSettings(s: Settings): RemoteKeySet = RemoteKeySet(fetch, s)

  def keysFor(parsed: Jwt.Parsed): Rx[Seq[JwtKey]] =
    val step = synchronized {
      val now         = settings.clock()
      val retryMillis =
        if lastError.isDefined && usableStale(now).isEmpty then
          math.min(settings.minRefreshSeconds, ColdRetrySeconds) * 1000
        else
          settings.minRefreshSeconds * 1000
      val fetchedRecently = lastFetchAt.exists(t => now - t < retryMillis)
      cached match
        case Some(c)
            if now < c.expiresAt &&
              (JwtVerifier.selectKeys(c.keys, parsed).nonEmpty || fetchedRecently) =>
          Step.Use(c.keys)
        case _ =>
          inFlight match
            case Some(f) =>
              Step.Wait(f)
            // Only a failed fetch delays the next one; expiry and a new kid fetch at once
            case None if lastError.isDefined && fetchedRecently =>
              usableStale(now)
                .map(Step.Use(_))
                .getOrElse(
                  Step.Fail(lastError.getOrElse(fetchFailed("the provider's keys are unavailable")))
                )
            case None =>
              val p = Promise[Seq[JwtKey]]()
              inFlight = Some(p.future)
              lastFetchAt = Some(now)
              Step.Start(p)
    }
    step match
      case Step.Use(keys) =>
        Rx.single(keys)
      case Step.Fail(e) =>
        Rx.exception(e)
      case Step.Wait(f) =>
        Rx.future(f)(using ExecutionContext.parasitic)
      case Step.Start(p) =>
        launch(p)
        Rx.future(p.future)(using ExecutionContext.parasitic)

  end keysFor

  private def usableStale(now: Long): Option[Seq[JwtKey]] = cached
    .filter(c => now < c.expiresAt + settings.maxStaleSeconds * 1000)
    .map(_.keys)

  private def launch(p: Promise[Seq[JwtKey]]): Unit =
    def complete(result: Try[Fetched]): Unit =
      val outcome = synchronized {
        if p.isCompleted then
          None
        else
          inFlight = None
          val now = settings.clock()
          result match
            case Success(fetched) =>
              val ttl = fetched
                .maxAgeSeconds
                .getOrElse(DefaultCacheSeconds)
                .max(MinCacheSeconds)
                .min(MaxCacheSeconds)
              cached = Some(Cached(fetched.keys, now + ttl * 1000))
              lastError = None
              Some(Success(fetched.keys))
            case Failure(e) =>
              lastError = Some(e)
              Some(usableStale(now).map(Success(_)).getOrElse(Failure(e)))
      }
      outcome.foreach(p.tryComplete)

    try
      RxRunner.run(fetch()) {
        case OnNext(v) =>
          complete(Success(v.asInstanceOf[Fetched]))
        case OnFailure(e) =>
          complete(Failure(e))
        case OnCompletion =>
          complete(Failure(fetchFailed("the provider sent no response")))
      }
    catch
      case e: Exception =>
        complete(Failure(e))

  end launch

end RemoteKeySet

private[auth] object RemoteKeySet:
  val MinCacheSeconds: Long     = 60
  val MaxCacheSeconds: Long     = 24 * 3600
  val DefaultCacheSeconds: Long = 3600
  val ColdRetrySeconds: Long    = 10

  case class Fetched(keys: Seq[JwtKey], maxAgeSeconds: Option[Long])

  case class Settings(
      minRefreshSeconds: Long = 300,
      maxStaleSeconds: Long = 24 * 3600,
      clock: () => Long = () => System.currentTimeMillis()
  )

  def fetchFailed(msg: String): JwtException = JwtException(JwtErrorCode.KeyFetchFailed, msg)

/** HTTP for discovery and key sets: HTTPS only, no redirects, no retries, short timeouts */
private[uni] object AuthHttp:
  val MaxBodyBytes: Int = 1024 * 1024

  lazy val client: HttpClientConfig = Http
    .client
    .withConnectTimeoutMillis(5000)
    .withReadTimeoutMillis(10000)
    .noRetry
    .noFollowRedirects
    .withMaxResponseBytes(MaxBodyBytes)

  /** Shared by every key set for the life of the process, so no fetch has a client to close */
  lazy val asyncClient = client.newAsyncClient

  /** HTTPS, or plain HTTP to a loopback address (for tests and local providers) */
  def isSecure(uri: String): Boolean =
    val lower = uri.toLowerCase
    if lower.startsWith("https://") then
      true
    else if lower.startsWith("http://") then
      val authority = lower.stripPrefix("http://").takeWhile(c => c != '/' && c != '?' && c != '#')
      if authority.contains('@') then
        false
      else
        val host =
          if authority.startsWith("[") then
            authority.takeWhile(_ != ']') + "]"
          else
            authority.takeWhile(_ != ':')
        HttpServerSecurity.isLoopbackHost(host)
    else
      false

  def requireSecure(uri: String, what: String): Unit =
    if !isSecure(uri) then
      throw IllegalArgumentException(s"The ${what} must use HTTPS (plain HTTP only to loopback)")

  /**
    * Sends `request` and reads the response, whatever its status. Reading stops once the body
    * exceeds [[MaxBodyBytes]], so check the result with [[isTooLarge]]. `onResponse` gets the
    * status and headers first, and may throw to refuse the body. `timeoutMillis` limits the whole
    * call, since a streamed body has no timeout of its own.
    */
  def send(
      request: Request,
      timeoutMillis: Long = client.readTimeoutMillis,
      onResponse: HttpResponse => Unit = _ => ()
  ): Rx[HttpResponse] = Rx
    .single(())
    .flatMap { _ =>
      var head: HttpResponse = null
      val body               = ByteArrayOutputStream()
      asyncClient
        .streamAnyStatus(
          request,
          resp =>
            onResponse(resp)
            head = resp
        )
        .map { chunk =>
          body.write(chunk, 0, chunk.length)
          body.size
        }
        // Cancels the download, which a failure thrown here would not do
        .takeThrough(_ > MaxBodyBytes)
        .lastOption
        .toRx
        .timeout(timeoutMillis)
        .map(_ => head.withContent(HttpContent.fromBytes(body.toByteArray, head.headers)))
    }
    .recoverWith { case e: Rx.TimeoutException =>
      // The timer thread serves the whole process, so don't run the waiting callers on it
      Rx.AsyncOp[HttpResponse](
        callback =>
          RxScheduler.blocking.execute(() => callback(Failure(e)))
          Cancelable.empty
        ,
        "AuthHttp.timeout"
      )
    }

  end send

  /** True when [[send]] cut the body, which then isn't the whole answer */
  def isTooLarge(resp: HttpResponse): Boolean = resp.content.length > MaxBodyBytes

  /** GETs a JSON document: its body and its Cache-Control header */
  def getJson(
      uri: String,
      what: String,
      timeoutMillis: Long = client.readTimeoutMillis
  ): Rx[(String, Option[String])] = send(
    Request.get(uri).addHeader(HttpHeader.Accept, "application/json"),
    timeoutMillis,
    resp =>
      if !resp.isSuccessful then
        throw RemoteKeySet.fetchFailed(s"${what} request answered HTTP ${resp.statusCode}")
  ).map { resp =>
      if isTooLarge(resp) then
        throw RemoteKeySet.fetchFailed(s"${what} is larger than ${MaxBodyBytes} bytes")
      (resp.content.toContentString, resp.header(HttpHeader.CacheControl))
    }
    .recover {
      case e: JwtException =>
        throw e
      case e: HttpException =>
        throw RemoteKeySet.fetchFailed(
          s"${what} request failed${e.statusCode.map(c => s" with HTTP ${c}").getOrElse("")}"
        )
      case e: Exception =>
        throw RemoteKeySet.fetchFailed(s"${what} request failed: ${e.getClass.getSimpleName}")
    }

  end getJson

  /** `max-age` of a Cache-Control header; `no-store` and `no-cache` count as 0 */
  def maxAgeSeconds(cacheControl: Option[String]): Option[Long] = cacheControl.flatMap { h =>
    val directives = h.split(',').map(_.trim.toLowerCase).toSeq
    if directives.exists(d => d == "no-store" || d == "no-cache") then
      Some(0L)
    else
      directives
        .collectFirst {
          case d if d.startsWith("max-age=") =>
            d.stripPrefix("max-age=").stripPrefix("\"").stripSuffix("\"").toLongOption
        }
        .flatten
        .map(_.max(0L))
  }

end AuthHttp
