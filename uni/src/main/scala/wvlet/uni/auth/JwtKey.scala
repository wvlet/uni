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

import wvlet.uni.cloud.Rsa
import wvlet.uni.util.Sha256

import java.math.BigInteger

/** The JWS algorithms that [[JwtVerifier]] accepts. `none` is not one of them. */
enum JwtAlgorithm(val name: String):
  /** RSASSA-PKCS1-v1_5 with SHA-256, used by most identity providers */
  case RS256 extends JwtAlgorithm("RS256")

  /** ECDSA on P-256 with SHA-256 */
  case ES256 extends JwtAlgorithm("ES256")

  /** HMAC with SHA-256, for tokens signed with a shared secret */
  case HS256 extends JwtAlgorithm("HS256")

object JwtAlgorithm:
  def fromName(name: String): Option[JwtAlgorithm] = values.find(_.name == name)

/**
  * A key that verifies JWT signatures. Each key is bound to one algorithm: a token is checked only
  * with keys whose algorithm equals the token's `alg` header, so an RSA public key can never be
  * used as an HMAC secret.
  */
sealed trait JwtKey:
  def algorithm: JwtAlgorithm

  /** The `kid` that tokens signed with this key carry. A key without one matches any `kid`. */
  def keyId: Option[String]

  private[auth] def verify(signingInput: Array[Byte], signature: Array[Byte]): Boolean

object JwtKey:
  /** The smallest RSA modulus accepted, in bits */
  val MinRsaBits: Int = 2048

  /** The shortest HS256 secret accepted, in bytes (RFC 7518 3.2) */
  val MinHmacSecretBytes: Int = 32

  /** An RSA public key for RS256 */
  final class Rs256 private[JwtKey] (
      val modulus: BigInteger,
      val publicExponent: BigInteger,
      val keyId: Option[String]
  ) extends JwtKey:
    def algorithm: JwtAlgorithm = JwtAlgorithm.RS256

    private[auth] def verify(signingInput: Array[Byte], signature: Array[Byte]): Boolean = Rsa
      .verifySha256(modulus, publicExponent, signingInput, signature)

    override def toString: String =
      s"JwtKey.Rs256(${modulus.bitLength()} bits${keyIdString(keyId)})"

  /** A P-256 public key for ES256 */
  final class Es256 private[JwtKey] (
      val x: BigInteger,
      val y: BigInteger,
      val keyId: Option[String]
  ) extends JwtKey:
    def algorithm: JwtAlgorithm = JwtAlgorithm.ES256

    private[auth] def verify(signingInput: Array[Byte], signature: Array[Byte]): Boolean = EcdsaP256
      .verify(x, y, signingInput, signature)

    override def toString: String = s"JwtKey.Es256(P-256${keyIdString(keyId)})"

  /** A shared secret for HS256. `toString` hides the secret. */
  final class Hs256 private[JwtKey] (secret: Array[Byte], val keyId: Option[String]) extends JwtKey:
    def algorithm: JwtAlgorithm = JwtAlgorithm.HS256

    private[uni] def sign(signingInput: Array[Byte]): Array[Byte] = Sha256.hmac(
      secret,
      signingInput
    )

    private[auth] def verify(signingInput: Array[Byte], signature: Array[Byte]): Boolean =
      constantTimeEquals(sign(signingInput), signature)

    override def toString: String = s"JwtKey.Hs256(****${keyIdString(keyId)})"

  /**
    * An RS256 key from its modulus and public exponent
    *
    * @throws JwtException
    *   with [[JwtErrorCode.InvalidKey]] when the modulus is shorter than [[MinRsaBits]] or the
    *   exponent is not an odd number above 1
    */
  def rs256(modulus: BigInteger, publicExponent: BigInteger, keyId: Option[String] = None): Rs256 =
    if modulus.signum() <= 0 || modulus.bitLength() < MinRsaBits then
      throw invalidKey(s"an RS256 modulus must have at least ${MinRsaBits} bits")
    if publicExponent.compareTo(BigInteger.ONE) <= 0 || !publicExponent.testBit(0) then
      throw invalidKey("an RS256 public exponent must be an odd number above 1")
    Rs256(modulus, publicExponent, keyId)

  /**
    * An ES256 key from the affine coordinates of its public point
    *
    * @throws JwtException
    *   with [[JwtErrorCode.InvalidKey]] when the point is not on P-256
    */
  def es256(x: BigInteger, y: BigInteger, keyId: Option[String] = None): Es256 =
    if !EcdsaP256.isOnCurve(x, y) then
      throw invalidKey("an ES256 public key must be a point on P-256")
    Es256(x, y, keyId)

  /**
    * An HS256 key. The secret is copied, so later changes to the array do not affect the key.
    *
    * @throws JwtException
    *   with [[JwtErrorCode.InvalidKey]] when the secret is shorter than [[MinHmacSecretBytes]]
    */
  def hs256(secret: Array[Byte], keyId: Option[String] = None): Hs256 =
    if secret.length < MinHmacSecretBytes then
      throw invalidKey(s"an HS256 secret must have at least ${MinHmacSecretBytes} bytes")
    Hs256(secret.clone(), keyId)

  private def keyIdString(keyId: Option[String]): String = keyId
    .map(k => s", kid=${k}")
    .getOrElse("")

  private def invalidKey(msg: String): JwtException = JwtException(JwtErrorCode.InvalidKey, msg)

  /** Compares two arrays in time that depends only on their lengths */
  private[auth] def constantTimeEquals(a: Array[Byte], b: Array[Byte]): Boolean =
    if a.length != b.length then
      false
    else
      var diff = 0
      var i    = 0
      while i < a.length do
        diff |= a(i) ^ b(i)
        i += 1
      diff == 0

end JwtKey
