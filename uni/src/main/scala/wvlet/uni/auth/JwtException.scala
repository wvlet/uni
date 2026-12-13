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

/** Why a key was refused or a token failed verification */
enum JwtErrorCode:
  /** A key is too weak or malformed */
  case InvalidKey

  /** The token is not a compact JWS with JSON header and claims */
  case Malformed

  /** The `alg` header is missing, `none`, or not one of [[JwtAlgorithm]], or `crit` is set */
  case UnsupportedAlgorithm

  /** No configured key has the token's algorithm and `kid` */
  case NoMatchingKey

  /** No matching key verifies the signature */
  case InvalidSignature

  /** `exp` is missing or in the past */
  case Expired

  /** `nbf` or `iat` is in the future */
  case NotYetValid

  /** `iss` does not equal the expected issuer */
  case InvalidIssuer

  /** `aud` contains none of the expected audiences */
  case InvalidAudience

  /** The provider's discovery document or key set could not be fetched or was invalid */
  case KeyFetchFailed

end JwtErrorCode

/**
  * A key was refused or a token failed verification. Messages never include the token or a key's
  * secret, so they are safe to log and to return to a client.
  */
class JwtException(val code: JwtErrorCode, message: String) extends Exception(message):
  override def getMessage: String = s"[${code}] ${message}"
