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

import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx

/** The parts of an OpenID Provider's discovery document that uni uses */
case class OidcProviderMetadata(
    issuer: String,
    jwksUri: String,
    authorizationEndpoint: Option[String] = None,
    tokenEndpoint: Option[String] = None,
    deviceAuthorizationEndpoint: Option[String] = None,
    userinfoEndpoint: Option[String] = None
)

/** OpenID Connect discovery (OpenID Connect Discovery 1.0) */
object Oidc:
  /** `issuer` without a trailing `/`, followed by `/.well-known/openid-configuration` */
  def discoveryUri(issuer: String): String =
    s"${issuer.stripSuffix("/")}/.well-known/openid-configuration"

  /**
    * A verifier for tokens from `issuer`, which must be the provider's issuer exactly as its tokens
    * carry it in `iss` (e.g. Auth0's ends with `/`; Microsoft Entra ID's is tenant-specific,
    * `https://login.microsoftonline.com/{tenant}/v2.0`). The first `verify` fetches the discovery
    * document and then the provider's keys. Set the audience with `withAudience`.
    *
    * @throws IllegalArgumentException
    *   when `issuer` is not HTTPS (plain HTTP is allowed only to a loopback address)
    */
  def verifier(issuer: String): JwksVerifier =
    AuthHttp.requireSecure(issuer, "issuer")
    val discovered = DiscoveredJwksUri(issuer)
    JwksVerifier(
      RemoteKeySet(() => discovered.fetchKeySet(), RemoteKeySet.Settings()),
      Jwt.verifier.withIssuer(issuer)
    )

  /**
    * Fetches and checks the discovery document of `issuer`. Fails with a [[JwtException]] of code
    * [[JwtErrorCode.KeyFetchFailed]] when it can't be fetched, its `issuer` differs from `issuer`,
    * or its `jwks_uri` is missing or not HTTPS.
    */
  def discover(issuer: String): Rx[OidcProviderMetadata] = Rx
    .single(AuthHttp.requireSecure(issuer, "issuer"))
    .flatMap(_ => AuthHttp.getJson(discoveryUri(issuer), "the discovery document"))
    .map((body, _) => parseMetadata(issuer, body))

  private[auth] def parseMetadata(issuer: String, json: String): OidcProviderMetadata =
    val doc =
      try
        JSON.parse(json) match
          case o: JSONObject =>
            o
          case _ =>
            throw RemoteKeySet.fetchFailed("the discovery document is not a JSON object")
      catch
        case e: JwtException =>
          throw e
        case _: Exception =>
          throw RemoteKeySet.fetchFailed("the discovery document is not JSON")
    def str(name: String): Option[String] = doc
      .get(name)
      .collect { case JSONString(s) =>
        s
      }
    // OpenID Connect Discovery 4.3: the issuer must be identical, so a document can't vouch for
    // another provider's tokens
    if !str("issuer").contains(issuer) then
      throw RemoteKeySet.fetchFailed("the discovery document's issuer is not the configured issuer")
    val jwksUri = str("jwks_uri").getOrElse(
      throw RemoteKeySet.fetchFailed("the discovery document has no jwks_uri")
    )
    if !AuthHttp.isSecure(jwksUri) then
      throw RemoteKeySet.fetchFailed("the discovery document's jwks_uri is not HTTPS")
    OidcProviderMetadata(
      issuer = issuer,
      jwksUri = jwksUri,
      authorizationEndpoint = str("authorization_endpoint"),
      tokenEndpoint = str("token_endpoint"),
      deviceAuthorizationEndpoint = str("device_authorization_endpoint"),
      userinfoEndpoint = str("userinfo_endpoint")
    )

  end parseMetadata

  /** Discovers `jwks_uri` once; a failed discovery or key-set fetch discovers again next time */
  private class DiscoveredJwksUri(issuer: String):
    @volatile
    private var jwksUri: Option[String] = None

    def fetchKeySet(): Rx[RemoteKeySet.Fetched] =
      val keys =
        jwksUri match
          case Some(uri) =>
            Jwks.fetchKeySet(uri)
          case None =>
            discover(issuer).flatMap { m =>
              jwksUri = Some(m.jwksUri)
              Jwks.fetchKeySet(m.jwksUri)
            }
      // The provider may have moved its keys
      keys.tapOnFailure(_ => jwksUri = None)

end Oidc
