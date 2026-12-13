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

import wvlet.uni.http.ContentType
import wvlet.uni.http.HttpContent
import wvlet.uni.http.HttpException
import wvlet.uni.http.HttpHeader
import wvlet.uni.http.HttpMaxRetryException
import wvlet.uni.http.HttpResponse
import wvlet.uni.http.Request
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx
import wvlet.uni.util.Base64
import wvlet.uni.util.SecureRandom
import wvlet.uni.util.Sha256
import wvlet.uni.util.URLEncoder

import java.util.concurrent.TimeUnit

/**
  * Tokens from an OAuth 2.0 token endpoint. `toString` never shows a token.
  *
  * @param expiresAtMillis
  *   when the access token expires (epoch milliseconds); None when the provider didn't say
  * @param idToken
  *   the OpenID Connect ID token, passed through unverified; verify it with
  *   `Oidc.verifier(issuer).withAudience(clientId)` before trusting its claims
  */
case class OAuthTokens(
    accessToken: String,
    expiresAtMillis: Option[Long] = None,
    refreshToken: Option[String] = None,
    idToken: Option[String] = None,
    scope: Option[String] = None
):
  /** True when the access token expires within `seconds` of `nowMillis` */
  def expiresWithin(seconds: Long, nowMillis: Long): Boolean = expiresAtMillis.exists(
    _ - seconds * 1000 <= nowMillis
  )

  override def toString: String =
    val parts =
      Seq("accessToken=****") ++ expiresAtMillis.map(t => s"expiresAtMillis=${t}") ++
        refreshToken.map(_ => "refreshToken=****") ++ idToken.map(_ => "idToken=****") ++
        scope.map(s => s"scope=${s}")
    s"OAuthTokens(${parts.mkString(", ")})"

  private[auth] def toJSON: String =
    val fields =
      Seq("access_token" -> JSONString(accessToken)) ++
        expiresAtMillis.map(t => "expires_at_millis" -> JSONLong(t)) ++
        refreshToken.map(t => "refresh_token" -> JSONString(t)) ++
        idToken.map(t => "id_token" -> JSONString(t)) ++ scope.map(s => "scope" -> JSONString(s))
    JSONObject(fields).toJSON

end OAuthTokens

object OAuthTokens:
  /** Reads tokens saved with `toJSON`; None when `json` is not such a document */
  private[auth] def fromJSON(json: String): Option[OAuthTokens] =
    try
      JSON.parse(json) match
        case o: JSONObject =>
          val obj = OAuth.Fields(o)
          obj
            .string("access_token")
            .map { access =>
              OAuthTokens(
                accessToken = access,
                expiresAtMillis = obj.long("expires_at_millis"),
                refreshToken = obj.string("refresh_token"),
                idToken = obj.string("id_token"),
                scope = obj.string("scope")
              )
            }
        case _ =>
          None
    catch
      case _: Exception =>
        None

end OAuthTokens

/**
  * An OAuth request failed. `error` is the provider's error code (RFC 6749 5.2, RFC 8628 3.5) or
  * one of the codes in the companion object. Messages never include a token, a code, or the
  * provider's `error_description`, so they are safe to log.
  */
class OAuthException(val error: String, message: String) extends Exception(message):
  override def getMessage: String = s"[${error}] ${message}"

object OAuthException:
  /** No tokens, or the provider refused the refresh token: the user must log in again */
  val LoginRequired: String = "login_required"

  /** The authorization response's `state` is missing or not the one this client sent */
  val InvalidState: String = "invalid_state"

  /** The provider's answer is not a valid OAuth response */
  val InvalidResponse: String = "invalid_response"

  /** The request didn't reach the provider, or it answered without an OAuth error */
  val RequestFailed: String = "request_failed"

  /** The user denied the request (RFC 6749 4.1.2.1, RFC 8628 3.5) */
  val AccessDenied: String = "access_denied"

  /** The device code expired before the user approved it (RFC 8628 3.5) */
  val ExpiredToken: String = "expired_token"

/**
  * An OAuth 2.0 public client (no client secret), as CLIs and browser apps are. Build one from the
  * provider's discovery document with [[OAuthClient.discover]].
  *
  *   - CLIs log in with [[deviceLogin]] (RFC 8628).
  *   - Browser apps log in with [[authorizationRequest]] and [[completeAuthorization]]: the
  *     authorization code flow with PKCE (RFC 7636). On Scala.js, `BrowserLogin` runs both steps.
  *   - [[tokenStore]] keeps the tokens fresh and attaches them to HTTP requests.
  *
  * Endpoints must be HTTPS (plain HTTP only to loopback). Token requests follow no redirects and
  * are not retried.
  */
case class OAuthClient(
    clientId: String,
    tokenEndpoint: String,
    authorizationEndpoint: Option[String] = None,
    deviceAuthorizationEndpoint: Option[String] = None,
    issuer: Option[String] = None,
    clock: () => Long = () => System.currentTimeMillis(),
    private[auth] val pollUnitMillis: Long = 1000
):
  def withAuthorizationEndpoint(uri: String): OAuthClient = copy(authorizationEndpoint = Some(uri))
  def noAuthorizationEndpoint(): OAuthClient              = copy(authorizationEndpoint = None)
  def withDeviceAuthorizationEndpoint(uri: String): OAuthClient = copy(deviceAuthorizationEndpoint =
    Some(uri)
  )

  def noDeviceAuthorizationEndpoint(): OAuthClient = copy(deviceAuthorizationEndpoint = None)

  /** The issuer that an authorization response's `iss` parameter must equal (RFC 9207) */
  def withIssuer(issuer: String): OAuthClient = copy(issuer = Some(issuer))
  def noIssuer(): OAuthClient                 = copy(issuer = None)

  /** The clock (epoch milliseconds) for token expiry */
  def withClock(clock: () => Long): OAuthClient = copy(clock = clock)

  private[auth] def withPollUnitMillis(millis: Long): OAuthClient = copy(pollUnitMillis = millis)

  /** A store for this client's tokens, in memory; see [[TokenStore.withFile]] */
  def tokenStore: TokenStore = TokenStore(this)

  /**
    * Starts the device authorization grant (RFC 8628). Show the user [[DeviceLogin.userCode]] and
    * [[DeviceLogin.verificationUri]], then run [[DeviceLogin.tokens]], which waits until the user
    * approves.
    *
    * @param params
    *   extra request parameters, such as `audience` for some providers
    */
  def deviceLogin(
      scopes: Seq[String] = Seq("openid"),
      params: Map[String, String] = Map.empty
  ): Rx[DeviceLogin] = Rx
    .single(())
    .flatMap { _ =>
      val endpoint = deviceAuthorizationEndpoint.getOrElse(
        throw IllegalArgumentException("The provider has no device authorization endpoint")
      )
      AuthHttp.requireSecure(endpoint, "device authorization endpoint")
      OAuth.checkParams(params)
      val startedAt = clock()
      OAuth
        .post(endpoint, Seq("client_id" -> clientId) ++ OAuth.scopeParam(scopes) ++ params.toSeq)
        .map(json => DeviceLogin.parse(this, json, startedAt))
    }

  /**
    * A new authorization request (authorization code flow with PKCE, S256). Send the user to
    * [[AuthorizationRequest.url]], keep the request until the provider redirects back to
    * `redirectUri`, then call [[completeAuthorization]].
    *
    * @param params
    *   extra request parameters, such as `audience` or `prompt`
    */
  def authorizationRequest(
      redirectUri: String,
      scopes: Seq[String] = Seq("openid"),
      params: Map[String, String] = Map.empty
  ): AuthorizationRequest =
    val endpoint = authorizationEndpoint.getOrElse(
      throw IllegalArgumentException("The provider has no authorization endpoint")
    )
    AuthHttp.requireSecure(endpoint, "authorization endpoint")
    AuthHttp.requireSecure(redirectUri, "redirect URI")
    OAuth.checkParams(params)
    val state     = OAuth.randomToken()
    val verifier  = OAuth.randomToken()
    val challenge = Base64.encodeUrl(Sha256.digest(verifier))
    val query     = (
      Seq("response_type" -> "code", "client_id" -> clientId, "redirect_uri" -> redirectUri) ++
        OAuth.scopeParam(scopes) ++
        Seq("state" -> state, "code_challenge" -> challenge, "code_challenge_method" -> "S256") ++
        params.toSeq
    ).map((k, v) => s"${URLEncoder.encode(k)}=${URLEncoder.encode(v)}").mkString("&")
    val sep =
      if endpoint.contains('?') then
        "&"
      else
        "?"
    AuthorizationRequest(s"${endpoint}${sep}${query}", redirectUri, state, verifier)

  end authorizationRequest

  /**
    * Exchanges the code in `callbackUri`, the URI the provider redirected the user to, for tokens.
    * Fails with [[OAuthException.InvalidState]] when its `state` is not `request`'s, with the
    * provider's `error` when the user didn't approve, and with [[OAuthException.InvalidResponse]]
    * when its `iss` is not [[issuer]].
    */
  def completeAuthorization(request: AuthorizationRequest, callbackUri: String): Rx[OAuthTokens] =
    Rx.single(())
      .flatMap { _ =>
        val query = Request.parseQueryString(
          callbackUri.takeWhile(_ != '#').dropWhile(_ != '?').drop(1)
        )
        def param(name: String): Option[String] = query.get(name).flatMap(_.headOption)
        val stateMatches                        = param("state").exists(s =>
          JwtKey.constantTimeEquals(s.getBytes("UTF-8"), request.state.getBytes("UTF-8"))
        )
        if !stateMatches then
          throw OAuthException(
            OAuthException.InvalidState,
            "The authorization response is not for this request"
          )
        param("error").foreach(e => throw OAuth.providerError(e))
        (param("iss"), issuer) match
          case (Some(iss), Some(expected)) if iss != expected =>
            throw OAuthException(
              OAuthException.InvalidResponse,
              "The authorization response came from another issuer"
            )
          case _ =>
        val code = param("code").getOrElse(
          throw OAuthException(
            OAuthException.InvalidResponse,
            "The authorization response has no code"
          )
        )
        tokenRequest(
          Seq(
            "grant_type"    -> "authorization_code",
            "code"          -> code,
            "redirect_uri"  -> request.redirectUri,
            "client_id"     -> clientId,
            "code_verifier" -> request.codeVerifier
          ),
          previousRefreshToken = None
        )
      }

  /**
    * New tokens for `refreshToken`. When the provider doesn't rotate the refresh token, the result
    * keeps `refreshToken` (RFC 6749 6). A refused refresh token fails with the provider's
    * `invalid_grant`.
    */
  def refresh(refreshToken: String): Rx[OAuthTokens] = tokenRequest(
    Seq("grant_type" -> "refresh_token", "refresh_token" -> refreshToken, "client_id" -> clientId),
    previousRefreshToken = Some(refreshToken)
  )

  private[auth] def tokenRequest(
      params: Seq[(String, String)],
      previousRefreshToken: Option[String]
  ): Rx[OAuthTokens] = Rx
    .single(AuthHttp.requireSecure(tokenEndpoint, "token endpoint"))
    .flatMap { _ =>
      val sentAt = clock()
      OAuth
        .post(tokenEndpoint, params)
        .map(json => OAuth.parseTokens(json, sentAt, previousRefreshToken))
    }

  override def toString: String =
    s"OAuthClient(clientId=${clientId}, tokenEndpoint=${tokenEndpoint})"

end OAuthClient

object OAuthClient:
  /**
    * A client for the provider `issuer`, with the endpoints from its discovery document (see
    * [[Oidc.discover]]). Fails with [[OAuthException.InvalidResponse]] when the document has no
    * `token_endpoint` or names an endpoint that is not HTTPS.
    */
  def discover(issuer: String, clientId: String): Rx[OAuthClient] = Oidc
    .discover(issuer)
    .map { m =>
      val endpoints =
        Seq(m.tokenEndpoint, m.authorizationEndpoint, m.deviceAuthorizationEndpoint).flatten
      if endpoints.exists(e => !AuthHttp.isSecure(e)) then
        throw OAuthException(
          OAuthException.InvalidResponse,
          "The discovery document names an endpoint that is not HTTPS"
        )
      OAuthClient(
        clientId = clientId,
        tokenEndpoint = m
          .tokenEndpoint
          .getOrElse(
            throw OAuthException(
              OAuthException.InvalidResponse,
              "The discovery document has no token_endpoint"
            )
          ),
        authorizationEndpoint = m.authorizationEndpoint,
        deviceAuthorizationEndpoint = m.deviceAuthorizationEndpoint,
        issuer = Some(m.issuer)
      )
    }

end OAuthClient

/**
  * A pending authorization code request. Keep it (e.g. in `sessionStorage`) until the provider
  * redirects back. `toString` hides `state` and the PKCE verifier.
  */
class AuthorizationRequest private[auth] (
    val url: String,
    val redirectUri: String,
    private[auth] val state: String,
    private[auth] val codeVerifier: String
):
  override def toString: String = s"AuthorizationRequest(redirectUri=${redirectUri})"

  /** Saves the request, verifier included, to keep it across the redirect */
  def toJSON: String =
    JSONObject(
      Seq(
        "url"           -> JSONString(url),
        "redirect_uri"  -> JSONString(redirectUri),
        "state"         -> JSONString(state),
        "code_verifier" -> JSONString(codeVerifier)
      )
    ).toJSON

object AuthorizationRequest:
  /** Reads a request saved with `toJSON`; None when `json` is not such a document */
  def fromJSON(json: String): Option[AuthorizationRequest] =
    try
      JSON.parse(json) match
        case o: JSONObject =>
          val f = OAuth.Fields(o)
          for
            url      <- f.string("url")
            redirect <- f.string("redirect_uri")
            state    <- f.string("state")
            verifier <- f.string("code_verifier")
          yield AuthorizationRequest(url, redirect, state, verifier)
        case _ =>
          None
    catch
      case _: Exception =>
        None

/**
  * A started device login (RFC 8628). Show [[userCode]] and [[verificationUri]] (or open
  * [[verificationUriComplete]]), then run [[tokens]]. `toString` hides the device code.
  */
class DeviceLogin private[auth] (
    client: OAuthClient,
    deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: Option[String],
    val expiresAtMillis: Long,
    val intervalSeconds: Long
):
  /**
    * Polls the token endpoint until the user approves (RFC 8628 3.4, 3.5): every
    * [[intervalSeconds]], 5 seconds slower after each `slow_down`. Fails with
    * [[OAuthException.AccessDenied]] when the user declines and [[OAuthException.ExpiredToken]]
    * when the code expires first.
    */
  def tokens: Rx[OAuthTokens] =
    val params = Seq(
      "grant_type"  -> DeviceLogin.GrantType,
      "device_code" -> deviceCode,
      "client_id"   -> client.clientId
    )
    def poll(interval: Long): Rx[OAuthTokens] =
      if client.clock() + interval * 1000 >= expiresAtMillis then
        Rx.exception(
          OAuthException(OAuthException.ExpiredToken, "The device code expired before approval")
        )
      else
        Rx.delay(interval * client.pollUnitMillis, TimeUnit.MILLISECONDS)
          .flatMap(_ => client.tokenRequest(params, previousRefreshToken = None))
          .recoverWith {
            case e: OAuthException if e.error == "authorization_pending" =>
              poll(interval)
            case e: OAuthException if e.error == "slow_down" =>
              poll(interval + 5)
          }
    poll(intervalSeconds)

  override def toString: String =
    s"DeviceLogin(userCode=${userCode}, verificationUri=${verificationUri})"

end DeviceLogin

object DeviceLogin:
  val GrantType: String = "urn:ietf:params:oauth:grant-type:device_code"

  private[auth] def parse(client: OAuthClient, json: String, startedAt: Long): DeviceLogin =
    val f                              = OAuth.Fields(OAuth.parseObject(json))
    def required(name: String): String = f
      .string(name)
      .getOrElse(
        throw OAuthException(
          OAuthException.InvalidResponse,
          s"The device authorization response has no ${name}"
        )
      )
    // Some providers still send the draft name verification_url
    val verificationUri = f
      .string("verification_uri")
      .orElse(f.string("verification_url"))
      .getOrElse(required("verification_uri"))
    val complete = f.string("verification_uri_complete")
    if (Seq(verificationUri) ++ complete).exists(u => !AuthHttp.isSecure(u)) then
      throw OAuthException(
        OAuthException.InvalidResponse,
        "The device authorization response's verification URI is not HTTPS"
      )
    val expiresIn = f
      .long("expires_in")
      .filter(_ > 0)
      .getOrElse(
        throw OAuthException(
          OAuthException.InvalidResponse,
          "The device authorization response has no expires_in"
        )
      )
    DeviceLogin(
      client,
      deviceCode = required("device_code"),
      userCode = required("user_code"),
      verificationUri = verificationUri,
      verificationUriComplete = complete,
      expiresAtMillis = startedAt + expiresIn * 1000,
      intervalSeconds = f.long("interval").filter(_ > 0).getOrElse(5L)
    )

  end parse

end DeviceLogin

private[auth] object OAuth:
  /** Parameters the client sets itself, which `params` can't override */
  private val reservedParams = Set(
    "response_type",
    "client_id",
    "redirect_uri",
    "scope",
    "state",
    "code_challenge",
    "code_challenge_method",
    "grant_type",
    "code",
    "code_verifier",
    "device_code",
    "refresh_token"
  )

  def checkParams(params: Map[String, String]): Unit = params
    .keys
    .find(reservedParams.contains)
    .foreach(k => throw IllegalArgumentException(s"The parameter ${k} is set by the client"))

  def scopeParam(scopes: Seq[String]): Seq[(String, String)] =
    if scopes.isEmpty then
      Seq.empty
    else
      Seq("scope" -> scopes.mkString(" "))

  /** 32 random bytes in base64url: 43 characters, as RFC 7636 4.1 recommends for the verifier */
  def randomToken(): String =
    val bytes = new Array[Byte](32)
    SecureRandom.getInstance.nextBytes(bytes)
    Base64.encodeUrl(bytes)

  /** A provider's `error` code; anything that isn't a plain code becomes `invalid_response` */
  def providerError(error: String): OAuthException =
    if error.matches("[A-Za-z0-9_.\\-]{1,64}") then
      error match
        case "authorization_pending" | "slow_down" =>
          OAuthException(error, "The user has not approved the device yet")
        case _ =>
          OAuthException(error, s"The provider answered ${error}")
    else
      OAuthException(OAuthException.InvalidResponse, "The provider answered an invalid error code")

  /** POSTs a form to an OAuth endpoint and returns the JSON body of a successful answer */
  def post(uri: String, params: Seq[(String, String)]): Rx[String] =
    val form = params
      .map((k, v) => s"${URLEncoder.encode(k)}=${URLEncoder.encode(v)}")
      .mkString("&")
    AuthHttp
      .asyncClient
      .send(
        Request
          .post(uri)
          .withContent(HttpContent.text(form, ContentType.ApplicationFormUrlEncoded))
          .addHeader(HttpHeader.Accept, "application/json")
      )
      .map(resp => body(resp))
      .recover {
        case e: OAuthException =>
          throw e
        case e: HttpMaxRetryException if e.response != null && e.response.statusCode > 0 =>
          throw errorOf(e.response)
        case e: HttpException if e.response.isDefined =>
          throw errorOf(e.response.get)
        case e: Exception =>
          throw OAuthException(
            OAuthException.RequestFailed,
            s"The request to the provider failed: ${e.getClass.getSimpleName}"
          )
      }

  end post

  private def body(resp: HttpResponse): String =
    if resp.content.length > AuthHttp.MaxBodyBytes then
      throw OAuthException(
        OAuthException.InvalidResponse,
        s"The provider's answer is larger than ${AuthHttp.MaxBodyBytes} bytes"
      )
    if !resp.isSuccessful then
      throw errorOf(resp)
    resp.contentAsString.getOrElse("")

  /** RFC 6749 5.2: an error answer is a JSON object with an `error` code */
  private def errorOf(resp: HttpResponse): OAuthException =
    val error =
      if resp.content.length > AuthHttp.MaxBodyBytes then
        None
      else
        try
          JSON.parse(resp.contentAsString.getOrElse("")) match
            case o: JSONObject =>
              Fields(o).string("error")
            case _ =>
              None
        catch
          case _: Exception =>
            None
    error
      .map(providerError)
      .getOrElse(
        OAuthException(
          OAuthException.RequestFailed,
          s"The provider answered HTTP ${resp.statusCode}"
        )
      )

  def parseObject(json: String): JSONObject =
    try
      JSON.parse(json) match
        case o: JSONObject =>
          o
        case _ =>
          throw OAuthException(
            OAuthException.InvalidResponse,
            "The provider's answer is not a JSON object"
          )
    catch
      case e: OAuthException =>
        throw e
      case _: Exception =>
        throw OAuthException(OAuthException.InvalidResponse, "The provider's answer is not JSON")

  /** RFC 6749 5.1: a token answer; only the Bearer token type is accepted */
  def parseTokens(json: String, sentAt: Long, previousRefreshToken: Option[String]): OAuthTokens =
    val f      = Fields(parseObject(json))
    val access = f
      .string("access_token")
      .getOrElse(
        throw OAuthException(
          OAuthException.InvalidResponse,
          "The token response has no access_token"
        )
      )
    if !f.string("token_type").exists(_.equalsIgnoreCase("bearer")) then
      throw OAuthException(
        OAuthException.InvalidResponse,
        "The token response's token_type is not Bearer"
      )
    OAuthTokens(
      accessToken = access,
      expiresAtMillis = f.long("expires_in").map(s => sentAt + s * 1000),
      refreshToken = f.string("refresh_token").orElse(previousRefreshToken),
      idToken = f.string("id_token"),
      scope = f.string("scope")
    )

  /** Typed reads of a JSON object's members */
  case class Fields(o: JSONObject):
    def string(name: String): Option[String] = o
      .get(name)
      .collect { case JSONString(s) =>
        s
      }

    /** A whole number, also when the provider sends it as a string or a double */
    def long(name: String): Option[Long] =
      o.get(name)
        .collect {
          case JSONLong(v) =>
            Some(v)
          case JSONDouble(v) if v.isWhole && math.abs(v) < 1e15 =>
            Some(v.toLong)
          case JSONString(s) =>
            s.toLongOption
        }
        .flatten

end OAuth
