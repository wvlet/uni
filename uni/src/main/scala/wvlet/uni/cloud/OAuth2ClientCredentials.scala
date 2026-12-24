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
package wvlet.uni.cloud

import wvlet.uni.auth.AuthHttp
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.HttpContent
import wvlet.uni.http.HttpSyncClient
import wvlet.uni.http.Request
import wvlet.uni.json.JSON.*
import wvlet.uni.util.URLEncoder

/**
  * An OAuth2 client-credentials token for a catalog client (Iceberg REST, Unity Catalog), cached
  * until shortly before it expires. The secret is a confidential client's, so this lives apart from
  * `wvlet.uni.auth`, whose logins are public-client only. `toString` never shows the secret or the
  * token.
  *
  * @param basicAuth
  *   send the client id and secret as HTTP Basic (Databricks) instead of in the form body
  */
private[uni] class OAuth2ClientCredentials(
    endpoint: String,
    clientId: String,
    clientSecret: String,
    scope: String,
    basicAuth: Boolean,
    http: HttpClientConfig,
    clock: () => Long
) extends AutoCloseable:
  import OAuth2ClientCredentials.*

  private var cached: Option[(String, Option[Long])] = None
  private var clientOpt: Option[HttpSyncClient]      = None

  private def client: HttpSyncClient = synchronized {
    clientOpt.getOrElse {
      val c =
        http.noRetry.noFollowRedirects.withMaxResponseBytes(AuthHttp.MaxBodyBytes).newSyncClient
      clientOpt = Some(c)
      c
    }
  }

  /** The current token, fetched again when it is within a minute of expiry */
  def token: String = synchronized {
    val now = clock()
    cached match
      case Some((t, expires)) if expires.forall(now < _ - RefreshMarginMillis) =>
        t
      case _ =>
        val (t, expires) = fetch(now)
        cached = Some((t, expires))
        t
  }

  /**
    * Drops the cached token after the server refused `sent` (a 401), unless another thread already
    * fetched a new one
    */
  def invalidate(sent: Option[String]): Unit = synchronized {
    if cached.map(t => s"Bearer ${t._1}") == sent then
      cached = None
  }

  private def fetch(now: Long): (String, Option[Long]) =
    if !AuthHttp.isSecure(endpoint) then
      throw CloudException(
        CloudErrorCode.InvalidConfig,
        "The OAuth2 token endpoint must use HTTPS (plain HTTP only to loopback)"
      )
    val credentialFields =
      if basicAuth then
        Seq.empty
      else
        Seq("client_id" -> clientId, "client_secret" -> clientSecret)
    val form =
      (Seq("grant_type" -> "client_credentials") ++ credentialFields ++ Seq("scope" -> scope))
        .map((k, v) => s"${URLEncoder.encode(k)}=${URLEncoder.encode(v)}")
        .mkString("&")
    val base = Request
      .post(endpoint)
      .setHeader("Accept", "application/json")
      .setHeader("Content-Type", "application/x-www-form-urlencoded")
      .withContent(HttpContent.bytes(form.getBytes("UTF-8")))
    // RFC 6749 2.3.1: the id and secret are form-encoded before Basic encoding
    val req =
      if basicAuth then
        base.withBasicAuth(URLEncoder.encode(clientId), URLEncoder.encode(clientSecret))
      else
        base
    val resp = CloudRest.exchangeCapped(client, req)
    if !resp.isSuccessful then
      // The token endpoint's error code only: its description may echo the request
      val code = CloudRest
        .parseObject(resp)
        .flatMap(CloudRest.str(_, "error"))
        .filter(_.matches("[A-Za-z0-9_.-]{1,64}"))
        .map(c => s": ${c}")
        .getOrElse("")
      throw CloudException(
        if resp.statusCode == 401 || resp.statusCode == 403 || resp.statusCode == 400 then
          CloudErrorCode.InvalidCredentials
        else
          CloudErrorCode.InvalidResponse
        ,
        s"The OAuth2 token request for client ${clientId} failed: HTTP ${resp.statusCode}${code}",
        Some(resp.statusCode)
      )
    if resp.content.length > AuthHttp.MaxBodyBytes then
      throw CloudException(
        CloudErrorCode.InvalidResponse,
        s"The OAuth2 token response is larger than ${AuthHttp.MaxBodyBytes} bytes"
      )
    val body  = CloudRest.parseObject(resp).getOrElse(JSONObject(Seq.empty))
    val token = CloudRest
      .str(body, "access_token")
      .getOrElse(
        throw CloudException(
          CloudErrorCode.InvalidResponse,
          "The OAuth2 token response has no access_token"
        )
      )
    val tokenType = CloudRest.str(body, "token_type").getOrElse("bearer").toLowerCase
    if tokenType != "bearer" && tokenType != "n_a" then
      throw CloudException(
        CloudErrorCode.InvalidResponse,
        s"Unsupported OAuth2 token type: ${tokenType.take(32)}"
      )
    val expires = body
      .get("expires_in")
      .collect { case n: JSONNumber =>
        now + CloudRest.toLong(n) * 1000L
      }
    (token, expires)

  end fetch

  def close(): Unit = synchronized {
    clientOpt.foreach(_.close())
    clientOpt = None
  }

  override def toString: String =
    s"OAuth2ClientCredentials(clientId=${clientId}, endpoint=${endpoint})"

end OAuth2ClientCredentials

private[uni] object OAuth2ClientCredentials:
  /** Tokens are fetched again this long before they expire */
  val RefreshMarginMillis: Long = 60 * 1000L
