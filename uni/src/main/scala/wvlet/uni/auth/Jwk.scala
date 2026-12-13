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
import wvlet.uni.util.Base64

import java.math.BigInteger

/** JSON Web Keys (RFC 7517) as [[JwtKey]]s */
object Jwk:
  /**
    * The signing keys of a JWK Set (`{"keys": [...]}`) that [[JwtVerifier]] can use. Other keys are
    * skipped rather than failing the set: encryption keys, symmetric keys, other key types and
    * curves, and keys too weak for the [[JwtKey]] constructors.
    *
    * @throws JwtException
    *   with [[JwtErrorCode.KeyFetchFailed]] when the document is not a JWK Set
    */
  def parseKeySet(json: String): Seq[JwtKey] =
    val keys =
      try
        JSON.parse(json) match
          case o: JSONObject =>
            o.get("keys")
          case _ =>
            None
      catch
        case _: Exception =>
          None
    keys match
      case Some(JSONArray(values)) =>
        values
          .collect { case o: JSONObject =>
            o
          }
          .flatMap(parseKey)
      case _ =>
        throw JwtException(JwtErrorCode.KeyFetchFailed, "the JWK Set has no keys array")

  /** One JWK as a [[JwtKey]], or None when it is not a usable signing key */
  def parseKey(jwk: JSONObject): Option[JwtKey] =
    def str(name: String): Option[String] = jwk
      .get(name)
      .collect { case JSONString(s) =>
        s
      }
    def bigInt(name: String): Option[BigInteger] = str(name).flatMap { s =>
      try
        Some(BigInteger(1, Base64.decodeUrl(s)))
      catch
        case _: IllegalArgumentException =>
          None
    }
    val kid                                    = str("kid")
    val forSigning                             = str("use").forall(_ == "sig")
    def algIs(expected: JwtAlgorithm): Boolean = str("alg").forall(_ == expected.name)
    if !forSigning then
      None
    else
      try
        str("kty") match
          case Some("RSA") if algIs(JwtAlgorithm.RS256) =>
            for
              n <- bigInt("n")
              e <- bigInt("e")
            yield JwtKey.rs256(n, e, kid)
          case Some("EC") if str("crv").contains("P-256") && algIs(JwtAlgorithm.ES256) =>
            for
              x <- bigInt("x")
              y <- bigInt("y")
            yield JwtKey.es256(x, y, kid)
          case _ =>
            None
      catch
        case e: JwtException if e.code == JwtErrorCode.InvalidKey =>
          None

  end parseKey

end Jwk
