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

import wvlet.uni.http.HttpHeader
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Request
import wvlet.uni.http.RequestAttribute
import wvlet.uni.http.Response
import wvlet.uni.http.RxHttpFilter
import wvlet.uni.http.RxHttpHandler
import wvlet.uni.http.ServiceException
import wvlet.uni.http.ServiceStatus
import wvlet.uni.log.LogSupport
import wvlet.uni.rx.Rx

import scala.util.Failure
import scala.util.Success

/**
  * An [[RxHttpFilter]] that requires an `Authorization: Bearer <token>` header, authenticates the
  * token, and passes the resulting identity to the handler as the request attribute `identity`:
  * {{{
  * case class User(id: String, email: Option[String])
  * object Auth:
  *   val Identity: RequestAttribute[User] = RequestAttribute("identity")
  *
  * val auth = AuthFilter(Auth.Identity, Oidc.verifier(issuer).withAudience("my-api")) { jwt =>
  *   User(jwt.subject.getOrElse(""), jwt.stringClaim("email"))
  * }.withPublicPaths("/", "/assets")
  * }}}
  *
  * Answers, following RFC 6750:
  *   - No `Authorization` header, or a scheme other than `Bearer`: 401 with
  *     `WWW-Authenticate: Bearer realm="..."`
  *   - Several `Authorization` headers, or a `Bearer` value that is not a token: 400 with
  *     `error="invalid_request"`
  *   - A [[JwtException]], or a [[ServiceException]] with `UNAUTHENTICATED_U13`, from
  *     `authenticate`: 401 with `error="invalid_token"`. The reason is logged at debug level only;
  *     the response never carries the token, claims, or the reason.
  *   - [[JwtErrorCode.KeyFetchFailed]]: the request fails with a 503 [[ServiceException]], since
  *     the token may be valid while the identity provider is unreachable
  *   - Any other failure of `authenticate` (e.g. a 403 thrown by the identity mapping) passes
  *     through unchanged.
  *
  * Add it after [[wvlet.uni.http.CorsFilter]], which answers preflights without credentials. Server
  * filters do not run on WebSocket connections.
  *
  * @param identity
  *   The attribute the identity is stored in
  * @param authenticate
  *   Turns a bearer token into an identity, or fails
  * @param realm
  *   The `realm` of the `WWW-Authenticate` challenge
  * @param publicPaths
  *   Paths served without authentication. See [[withPublicPaths]]
  * @param optionalAuthPaths
  *   Paths that accept requests without a token. See [[withOptionalAuthPaths]]
  */
case class AuthFilter[A](
    identity: RequestAttribute[A],
    authenticate: String => Rx[A],
    realm: String = "api",
    publicPaths: Seq[String] = Nil,
    optionalAuthPaths: Seq[String] = Nil
) extends RxHttpFilter
    with LogSupport:
  import AuthFilter.*

  require(isValidRealm(realm), s"Invalid realm: ${realm}")
  (publicPaths ++ optionalAuthPaths).foreach { p =>
    require(p.startsWith("/"), s"A path must start with /: ${p}")
  }

  /** The `realm` of the `WWW-Authenticate` challenge: printable ASCII without `"` or `\` */
  def withRealm(realm: String): AuthFilter[A] = this.copy(realm = realm)

  /**
    * Serve these paths without reading `Authorization`, e.g. UI assets and health checks. Each
    * entry matches itself and the paths below it (`/assets` matches `/assets/app.js`, not
    * `/assets2`); `/` matches only the root. A request path containing `%`, `\`, an empty segment,
    * or a `.` or `..` segment never matches, so it is authenticated.
    */
  def withPublicPaths(paths: String*): AuthFilter[A] = this.copy(publicPaths = paths)

  /**
    * Let requests without an `Authorization` header through to these paths, with no identity
    * attribute. A request that sends one is still authenticated: a bad token, or a scheme other
    * than `Bearer`, is refused. Paths match as in [[withPublicPaths]].
    */
  def withOptionalAuthPaths(paths: String*): AuthFilter[A] = this.copy(optionalAuthPaths = paths)

  override def apply(request: Request, next: RxHttpHandler): Rx[Response] =
    val path = request.path
    if matchesAny(publicPaths, path) then
      next.handle(request)
    else
      bearerToken(request) match
        case Credentials.Missing if matchesAny(optionalAuthPaths, path) =>
          next.handle(request)
        case Credentials.Missing | Credentials.OtherScheme =>
          Rx.single(challenge(HttpStatus.Unauthorized_401, None))
        case Credentials.Invalid =>
          Rx.single(challenge(HttpStatus.BadRequest_400, Some("invalid_request")))
        case Credentials.Token(token) =>
          Rx.single(token)
            .flatMap(authenticate)
            .transformRx {
              case Success(id) =>
                next.handle(request.withAttribute(identity, id))
              case Failure(e) =>
                reject(e)
            }

  private def reject(e: Throwable): Rx[Response] =
    e match
      case e: JwtException if e.code == JwtErrorCode.KeyFetchFailed =>
        Rx.exception(
          ServiceStatus.UNAVAILABLE_I2.newException(IdentityProviderUnavailable, e).noStackTrace
        )
      case e: JwtException =>
        debug(s"Rejected a bearer token: ${e.getMessage}")
        Rx.single(challenge(HttpStatus.Unauthorized_401, Some("invalid_token")))
      case e: ServiceException if e.status == ServiceStatus.UNAUTHENTICATED_U13 =>
        debug(s"Rejected a bearer token: ${e.getMessage}")
        Rx.single(challenge(HttpStatus.Unauthorized_401, Some("invalid_token")))
      case other =>
        Rx.exception(other)

  private def challenge(status: HttpStatus, error: Option[String]): Response =
    val value = error.foldLeft(s"""Bearer realm="${realm}"""")((v, e) => s"""${v}, error="${e}"""")
    Response(status).setHeader(HttpHeader.WWWAuthenticate, value).withTextContent(status.reason)

end AuthFilter

object AuthFilter:

  /** Authenticate bearer tokens with `verifier`, then map the verified token to an identity */
  def apply[A](identity: RequestAttribute[A], verifier: JwtVerifier)(
      toIdentity: Jwt => A
  ): AuthFilter[A] = AuthFilter(identity, token => Rx.single(toIdentity(verifier.verify(token))))

  /**
    * Authenticate bearer tokens with an identity provider's keys (`Oidc.verifier` or
    * `Jwks.verifier`), then map the verified token to an identity
    */
  def apply[A](identity: RequestAttribute[A], verifier: JwksVerifier)(
      toIdentity: Jwt => A
  ): AuthFilter[A] = AuthFilter(identity, token => verifier.verify(token).map(toIdentity))

  private[auth] val IdentityProviderUnavailable = "Identity provider unavailable"

  private enum Credentials:
    case Missing
    case OtherScheme
    case Invalid
    case Token(value: String)

  private def bearerToken(request: Request): Credentials =
    request.headerValues(HttpHeader.Authorization) match
      case Seq() =>
        Credentials.Missing
      case Seq(value) =>
        val sep    = value.indexOf(' ')
        val scheme =
          if sep < 0 then
            value
          else
            value.substring(0, sep)
        if !scheme.equalsIgnoreCase("Bearer") then
          Credentials.OtherScheme
        else
          val token =
            if sep < 0 then
              ""
            else
              value.substring(sep + 1).dropWhile(_ == ' ')
          if isToken68(token) then
            Credentials.Token(token)
          else
            Credentials.Invalid
      case _ =>
        Credentials.Invalid

  // RFC 6750 b64token: 1*( ALPHA / DIGIT / "-" / "." / "_" / "~" / "+" / "/" ) *"="
  private def isToken68(s: String): Boolean =
    val body = s.reverse.dropWhile(_ == '=').reverse
    body.nonEmpty &&
    body.forall { c =>
      (c >= 'a' && c <= 'z') ||
      (c >= 'A' && c <= 'Z') ||
      (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~' || c == '+' || c == '/'
    }

  private def isValidRealm(realm: String): Boolean = realm.forall(c =>
    c >= 0x20 && c < 0x7f && c != '"' && c != '\\'
  )

  /**
    * Whether `path` is one of `prefixes` or below one. Matching is on the raw path because the
    * router matches raw paths: decoding here could let `/%61ssets/data` skip authentication while
    * the router sends it to `/:tenant/data`.
    */
  private[auth] def matchesAny(prefixes: Seq[String], path: String): Boolean =
    prefixes.nonEmpty && isPlainPath(path) &&
      prefixes.exists { p =>
        if p == "/" then
          path == "/"
        else
          val prefix = p.stripSuffix("/")
          path == prefix || path.startsWith(prefix + "/")
      }

  private def isPlainPath(path: String): Boolean =
    path.startsWith("/") && !path.exists(c => c == '%' || c == '\\' || c < 0x20 || c == 0x7f) && {
      val segments = path.substring(1).split("/", -1)
      // An empty segment is allowed only as a trailing slash
      !segments.exists(s => s == "." || s == "..") && !segments.init.exists(_.isEmpty)
    }

end AuthFilter
