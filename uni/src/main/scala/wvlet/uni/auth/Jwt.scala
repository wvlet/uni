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
import wvlet.uni.cloud.RsaPrivateKey
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.util.Base64

import java.time.Instant

/**
  * A JWT whose signature and claims [[JwtVerifier]] has checked.
  *
  * `toString` shows the algorithm, `kid`, issuer, and subject only: never the token, its signature,
  * or other claims.
  */
final class Jwt private[auth] (val header: JSONObject, val claims: JSONObject):
  def algorithm: JwtAlgorithm =
    header
      .get("alg")
      .collect { case JSONString(a) =>
        a
      }
      .flatMap(JwtAlgorithm.fromName)
      .get

  def keyId: Option[String]   = stringClaimIn(header, "kid")
  def issuer: Option[String]  = stringClaim("iss")
  def subject: Option[String] = stringClaim("sub")

  /** `aud`, which may be a string or an array of strings in the token */
  def audience: Seq[String] = stringsClaim("aud")

  def expiresAt: Option[Instant] = timeClaim("exp")
  def notBefore: Option[Instant] = timeClaim("nbf")
  def issuedAt: Option[Instant]  = timeClaim("iat")

  /** A claim as JSON, e.g. a custom `groups` or `org` claim */
  def claim(name: String): Option[JSONValue] = claims.get(name)

  /** A string claim, e.g. `email`. None when absent or not a string. */
  def stringClaim(name: String): Option[String] = stringClaimIn(claims, name)

  /** A claim holding a string or an array of strings, e.g. `groups` */
  def stringsClaim(name: String): Seq[String] = Jwt.strings(claims, name)

  private def timeClaim(name: String): Option[Instant] = Jwt
    .numericDate(claims, name)
    .map(Instant.ofEpochSecond)

  private def stringClaimIn(obj: JSONObject, name: String): Option[String] = obj
    .get(name)
    .collect { case JSONString(s) =>
      s
    }

  override def toString: String =
    val parts =
      Seq(Some(algorithm.name), keyId.map(k => s"kid=${k}"), issuer.map(i => s"iss=${i}"))
        .flatten ++ subject.map(s => s"sub=${s}")
    parts.mkString("Jwt(", ", ", ")")

end Jwt

object Jwt:
  /** A verifier that still needs keys, an issuer (or `noIssuerCheck`), and an audience */
  def verifier: JwtVerifier = JwtVerifier()

  /** A numeric date claim in whole seconds. Fractions are dropped (RFC 7519 2). */
  private[auth] def numericDate(claims: JSONObject, name: String): Option[Long] =
    val seconds =
      claims.get(name) match
        case None =>
          None
        case Some(JSONLong(v)) =>
          Some(v)
        case Some(JSONDouble(v)) if !v.isNaN && !v.isInfinite =>
          Some(math.floor(v).toLong)
        case Some(_) =>
          throw JwtException(JwtErrorCode.Malformed, s"the ${name} claim is not a number")
    // Bounded so that skew arithmetic can't overflow and Instant.ofEpochSecond can't throw
    if seconds.exists(t => t < 0 || t > MaxNumericDate) then
      throw JwtException(JwtErrorCode.Malformed, s"the ${name} claim is out of range")
    seconds

  /** 9999-12-31T23:59:59Z */
  private val MaxNumericDate = 253402300799L

  /** A claim holding a string or an array of strings */
  private[auth] def strings(obj: JSONObject, name: String): Seq[String] =
    obj.get(name) match
      case Some(JSONString(s)) =>
        Seq(s)
      case Some(JSONArray(values)) =>
        values.collect { case JSONString(s) =>
          s
        }
      case _ =>
        Seq.empty

  /**
    * The signed parts of a compact JWS, before any check. Only [[JwtVerifier]] builds this from
    * untrusted input.
    */
  private[auth] case class Parsed(
      header: JSONObject,
      algorithm: JwtAlgorithm,
      keyId: Option[String],
      signingInput: Array[Byte],
      payload: Array[Byte],
      signature: Array[Byte]
  )

  /** Splits and decodes a compact JWS and reads its header; does not verify anything */
  private[auth] def parse(token: String, maxLength: Int): Parsed =
    if token.length > maxLength then
      throw malformed(s"the token is longer than ${maxLength} characters")
    val first  = token.indexOf('.')
    val second =
      if first < 0 then
        -1
      else
        token.indexOf('.', first + 1)
    if first < 0 || second < 0 || token.indexOf('.', second + 1) >= 0 then
      throw malformed("a JWT has three parts separated by '.'")
    val header = jsonObject(decodePart(token.substring(0, first), "header"), "header")
    if header.get("crit").isDefined then
      throw JwtException(JwtErrorCode.UnsupportedAlgorithm, "the crit header is not supported")
    val algorithm =
      header.get("alg") match
        case Some(JSONString(name)) =>
          JwtAlgorithm
            .fromName(name)
            .getOrElse(
              throw JwtException(
                JwtErrorCode.UnsupportedAlgorithm,
                s"unsupported alg: ${JSON.quoteJSONString(name.take(16))}"
              )
            )
        case _ =>
          throw JwtException(JwtErrorCode.UnsupportedAlgorithm, "the alg header is missing")
    val keyId =
      header.get("kid") match
        case None =>
          None
        case Some(JSONString(k)) =>
          Some(k)
        case Some(_) =>
          throw malformed("the kid header is not a string")
    // Decode the rest after alg, so `alg: none` with an empty signature reports the algorithm
    val payload   = decodePart(token.substring(first + 1, second), "payload")
    val signature = decodePart(token.substring(second + 1), "signature")
    Parsed(
      header,
      algorithm,
      keyId,
      token.substring(0, second).getBytes("US-ASCII"),
      payload,
      signature
    )

  end parse

  private[auth] def jsonObject(bytes: Array[Byte], part: String): JSONObject =
    val value =
      try
        JSON.parse(String(bytes, "UTF-8"))
      catch
        case _: Exception =>
          throw malformed(s"the ${part} is not JSON")
    value match
      case o: JSONObject =>
        // RFC 7515 4 and RFC 7519 4: reject duplicate names rather than guess which one counts
        if o.v.map(_._1).distinct.size != o.v.size then
          throw malformed(s"the ${part} has duplicate names")
        o
      case _ =>
        throw malformed(s"the ${part} is not a JSON object")

  private def decodePart(part: String, name: String): Array[Byte] =
    if part.isEmpty then
      throw malformed(s"the ${name} is empty")
    try
      Base64.decodeUrl(part)
    catch
      case _: IllegalArgumentException =>
        throw malformed(s"the ${name} is not unpadded Base64url")

  private def malformed(msg: String): JwtException = JwtException(JwtErrorCode.Malformed, msg)

end Jwt

/**
  * Checks JWTs: the signature with one of the configured keys, then `exp`, `nbf`, `iat`, `iss`, and
  * `aud`. Build one per identity provider and share it; it is immutable.
  *
  * The issuer and audience checks are on by default: [[verify]] refuses to run until each has an
  * expected value or is turned off with [[noIssuerCheck]] or [[noAudienceCheck]].
  */
case class JwtVerifier(
    keys: Seq[JwtKey] = Seq.empty,
    issuer: Option[String] = None,
    checkIssuer: Boolean = true,
    audiences: Seq[String] = Seq.empty,
    checkAudience: Boolean = true,
    clockSkewSeconds: Long = 60,
    maxTokenLength: Int = 16384,
    clock: () => Long = () => System.currentTimeMillis()
):
  def withKeys(keys: JwtKey*): JwtVerifier    = this.copy(keys = keys)
  def withIssuer(issuer: String): JwtVerifier = this.copy(issuer = Some(issuer), checkIssuer = true)

  /** Accept tokens from any issuer, e.g. when the keys belong to one issuer only */
  def noIssuerCheck(): JwtVerifier = this.copy(issuer = None, checkIssuer = false)

  /** Accept tokens whose `aud` contains any of `audiences` */
  def withAudience(audiences: String*): JwtVerifier = this.copy(
    audiences = audiences,
    checkAudience = true
  )

  /** Accept tokens issued to any client. Only for keys that sign tokens for this service alone. */
  def noAudienceCheck(): JwtVerifier = this.copy(audiences = Seq.empty, checkAudience = false)

  /** The allowance for clock differences in the `exp`, `nbf`, and `iat` checks */
  def withClockSkewSeconds(seconds: Long): JwtVerifier = this.copy(clockSkewSeconds = seconds)

  /** Tokens longer than this are refused before decoding */
  def withMaxTokenLength(length: Int): JwtVerifier = this.copy(maxTokenLength = length)

  /** The current time in epoch milliseconds, for tests */
  def withClock(clock: () => Long): JwtVerifier = this.copy(clock = clock)

  /**
    * Verifies `token` and returns its claims
    *
    * @throws JwtException
    *   when the token is malformed, no key verifies it, or a claim check fails
    * @throws IllegalStateException
    *   when the issuer or audience check is on but has no expected value
    */
  def verify(token: String): Jwt =
    checkConfigured()
    val parsed = Jwt.parse(token, maxTokenLength)
    verifyParsed(parsed, keys)

  private[auth] def checkConfigured(): Unit =
    if checkIssuer && issuer.isEmpty then
      throw IllegalStateException("Set withIssuer(...) or call noIssuerCheck()")
    if checkAudience && audiences.isEmpty then
      throw IllegalStateException("Set withAudience(...) or call noAudienceCheck()")

  /** Checks a parsed token against `keys` instead of the configured ones */
  private[auth] def verifyParsed(parsed: Jwt.Parsed, keys: Seq[JwtKey]): Jwt =
    val candidates = JwtVerifier.selectKeys(keys, parsed)
    if candidates.isEmpty then
      throw JwtException(
        JwtErrorCode.NoMatchingKey,
        s"no ${parsed.algorithm.name} key${parsed
            .keyId
            .map(k => s" with kid ${JSON.quoteJSONString(k.take(64))}")
            .getOrElse("")}"
      )
    if !candidates.exists(_.verify(parsed.signingInput, parsed.signature)) then
      throw JwtException(JwtErrorCode.InvalidSignature, "the signature does not verify")

    // Parse the claims only after the signature checks out
    val claims = Jwt.jsonObject(parsed.payload, "payload")
    checkClaims(claims)
    Jwt(parsed.header, claims)

  end verifyParsed

  private def checkClaims(claims: JSONObject): Unit =
    val now = Math.floorDiv(clock(), 1000L)
    Jwt.numericDate(claims, "exp") match
      case None =>
        throw JwtException(JwtErrorCode.Expired, "the token has no exp claim")
      case Some(exp) if now >= exp + clockSkewSeconds =>
        throw JwtException(JwtErrorCode.Expired, "the token has expired")
      case _ =>
    Jwt
      .numericDate(claims, "nbf")
      .foreach { nbf =>
        if now + clockSkewSeconds < nbf then
          throw JwtException(JwtErrorCode.NotYetValid, "the token is not valid yet (nbf)")
      }
    Jwt
      .numericDate(claims, "iat")
      .foreach { iat =>
        if now + clockSkewSeconds < iat then
          throw JwtException(JwtErrorCode.NotYetValid, "the token was issued in the future (iat)")
      }
    issuer.foreach { expected =>
      claims.get("iss") match
        case Some(JSONString(`expected`)) =>
        case _                            =>
          throw JwtException(JwtErrorCode.InvalidIssuer, "the iss claim is not the expected issuer")
    }
    if checkAudience then
      if !Jwt.strings(claims, "aud").exists(audiences.contains) then
        throw JwtException(JwtErrorCode.InvalidAudience, "the aud claim has no expected audience")

  end checkClaims

  override def toString: String =
    s"JwtVerifier(keys=${keys.mkString("[", ", ", "]")}, issuer=${issuer.getOrElse(
        "(any)"
      )}, audiences=${
        if checkAudience then
          audiences.mkString("[", ", ", "]")
        else
          "(any)"
      })"

end JwtVerifier

object JwtVerifier:
  /**
    * Keys of the token's algorithm whose `kid` equals the token's. A token without `kid`, or a key
    * without one, matches on the algorithm alone.
    */
  private[auth] def selectKeys(keys: Seq[JwtKey], parsed: Jwt.Parsed): Seq[JwtKey] =
    val sameAlg = keys.filter(_.algorithm == parsed.algorithm)
    parsed.keyId match
      case None =>
        sameAlg
      case Some(kid) =>
        sameAlg.filter(k => k.keyId.isEmpty || k.keyId.contains(kid))

/** Signs JWTs for uni's own clients (OAuth assertions) and tests */
private[uni] object JwtSigner:
  def rs256(key: RsaPrivateKey, claims: JSONObject, keyId: Option[String] = None): String = sign(
    JwtAlgorithm.RS256,
    claims,
    keyId,
    input => Rsa.signSha256(key, input)
  )

  def hs256(key: JwtKey.Hs256, claims: JSONObject): String = sign(
    JwtAlgorithm.HS256,
    claims,
    key.keyId,
    key.sign
  )

  private def sign(
      alg: JwtAlgorithm,
      claims: JSONObject,
      keyId: Option[String],
      signer: Array[Byte] => Array[Byte]
  ): String =
    val header = JSONObject(
      Seq("alg" -> JSONString(alg.name), "typ" -> JSONString("JWT")) ++
        keyId.map(k => "kid" -> JSONString(k))
    )
    val signingInput =
      s"${Base64.encodeUrl(header.toJSON.getBytes("UTF-8"))}.${Base64.encodeUrl(
          claims.toJSON.getBytes("UTF-8")
        )}"
    s"${signingInput}.${Base64.encodeUrl(signer(signingInput.getBytes("US-ASCII")))}"

end JwtSigner
