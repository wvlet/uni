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

import wvlet.uni.json.JSON.*
import wvlet.uni.test.UniTest
import wvlet.uni.util.Base64

import java.math.BigInteger
import java.time.Instant

class JwtTest extends UniTest:
  private def b64(s: String): BigInteger = BigInteger(1, Base64.decodeUrl(s))
  private def enc(s: String): String     = Base64.encodeUrl(s.getBytes("UTF-8"))

  // RFC 7515 Appendix A: the same claims, signed three ways
  private val rfcPayload =
    "eyJpc3MiOiJqb2UiLA0KICJleHAiOjEzMDA4MTkzODAsDQogImh0dHA6Ly9leGFtcGxlLmNvbS9pc19yb290Ijp0cnVlfQ"

  private val rfcExp = 1300819380L

  // A.1 HS256
  private val rfcHmacKey = JwtKey.hs256(
    Base64.decodeUrl(
      "AyM1SysPpbyDfgZld3umj1qzKObwVMkoqQ-EstJQLr_T-1qS0gZH75aKtMN3Yj0iPS4hcgUuTwjAzZr1Z9CAow"
    )
  )

  private val rfcHs256Token =
    s"eyJ0eXAiOiJKV1QiLA0KICJhbGciOiJIUzI1NiJ9.${rfcPayload}.dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"

  // A.2 RS256
  private val rfcRsaKey = JwtKey.rs256(
    b64(
      "ofgWCuLjybRlzo0tZWJjNiuSfb4p4fAkd_wWJcyQoTbji9k0l8W26mPddxHmfHQp-Vaw-4qPCJrcS2mJPMEzP1Pt0Bm4d4QlL-yRT-SFd2lZS-pCgNMsD1W_YpRPEwOWvG6b32690r2jZ47soMZo9wGzjb_7OMg0LOL-bSf63kpaSHSXndS5z5rexMdbBYUsLA9e-KXBdQOS-UTo7WTBEMa2R2CapHg665xsmtdVMTBQY4uDZlxvb3qCo5ZwKh9kG4LT6_I5IhlJH7aGhyxXFvUK-DWNmoudF8NAco9_h9iaGNj8q2ethFkMLs91kzk2PAcDTW9gb54h4FRWyuXpoQ"
    ),
    b64("AQAB")
  )

  private val rfcRs256Token =
    s"eyJhbGciOiJSUzI1NiJ9.${rfcPayload}.cC4hiUPoj9Eetdgtv3hF80EGrhuB__dzERat0XF9g2VtQgr9PJbu3XOiZj5RZmh7AAuHIm4Bh-0Qc_lF5YKt_O8W2Fp5jujGbds9uJdbF9CUAr7t1dnZcAcQjbKBYNX4BAynRFdiuB--f_nZLgrnbyTyWzO75vRK5h6xBArLIARNPvkSjtQBMHlb1L07Qe7K0GarZRmB_eSN9383LcOLn6_dO--xi12jzDwusC-eOkHWEsqtFZESc6BfI7noOPqvhJ1phCnvWh6IeYI2w9QOYEUipUTI8np6LbgGY9Fs98rqVt5AXLIhWkWywlVmtVrBp0igcN_IoypGlUPQGe77Rw"

  // A.3 ES256
  private val rfcEcKey = JwtKey.es256(
    b64("f83OJ3D2xF1Bg8vub9tLe1gHMzV76e8Tus9uPHvRVEU"),
    b64("x_FEzRu9m36HLN_tue659LNpXW6pCyStikYjKIWI5a0")
  )

  private val rfcEs256Token =
    s"eyJhbGciOiJFUzI1NiJ9.${rfcPayload}.DtEhU3ljbEg8L38VWAfUAqOyKAM6-Xx-F4GawxaepmXFCgfTjDxw5djxLa8ISlSApmWQxfKTUJqPP3-Kg6NU1Q"

  private def rfcVerifier(keys: JwtKey*): JwtVerifier = Jwt
    .verifier
    .withKeys(keys*)
    .withIssuer("joe")
    .noAudienceCheck()
    .withClock(() => (rfcExp - 100) * 1000)

  private def failsWith(code: JwtErrorCode)(body: => Any): JwtException =
    val e = intercept[JwtException] {
      body
    }
    e.code shouldBe code
    e

  // Tokens with chosen claims, signed with a test secret
  private val secret     = JwtKey.hs256("0123456789abcdef0123456789abcdef".getBytes("UTF-8"))
  private val now        = 1700000000L
  private val baseClaims = Seq(
    "iss" -> JSONString("https://idp.example.com"),
    "sub" -> JSONString("user-1"),
    "aud" -> JSONString("wvlet"),
    "iat" -> JSONLong(now - 10),
    "exp" -> JSONLong(now + 300)
  )

  private def token(claims: (String, JSONValue)*): String =
    val overridden = claims.map(_._1).toSet
    JwtSigner.hs256(secret, JSONObject(baseClaims.filterNot(c => overridden(c._1)) ++ claims))

  private def removing(name: String): String = JwtSigner.hs256(
    secret,
    JSONObject(baseClaims.filterNot(_._1 == name))
  )

  private val verifier = Jwt
    .verifier
    .withKeys(secret)
    .withIssuer("https://idp.example.com")
    .withAudience("wvlet")
    .withClock(() => now * 1000)

  private def unsigned(header: String, payload: String, signature: String = "AAAA"): String =
    s"${enc(header)}.${enc(payload)}.${signature}"

  test("RFC 7515 A.1 HS256") {
    val jwt = rfcVerifier(rfcHmacKey).verify(rfcHs256Token)
    jwt.algorithm shouldBe JwtAlgorithm.HS256
    jwt.issuer shouldBe Some("joe")
    jwt.expiresAt shouldBe Some(Instant.ofEpochSecond(rfcExp))
    jwt.claim("http://example.com/is_root") shouldBe Some(JSONBoolean(true))
  }

  test("RFC 7515 A.2 RS256") {
    rfcVerifier(rfcRsaKey).verify(rfcRs256Token).algorithm shouldBe JwtAlgorithm.RS256
  }

  test("RFC 7515 A.3 ES256") {
    rfcVerifier(rfcEcKey).verify(rfcEs256Token).algorithm shouldBe JwtAlgorithm.ES256
  }

  test("keys are tried only for their own algorithm") {
    val all = rfcVerifier(rfcHmacKey, rfcRsaKey, rfcEcKey)
    all.verify(rfcHs256Token).algorithm shouldBe JwtAlgorithm.HS256
    all.verify(rfcRs256Token).algorithm shouldBe JwtAlgorithm.RS256
    all.verify(rfcEs256Token).algorithm shouldBe JwtAlgorithm.ES256
    failsWith(JwtErrorCode.NoMatchingKey) {
      rfcVerifier(rfcRsaKey).verify(rfcHs256Token)
    }
    failsWith(JwtErrorCode.NoMatchingKey) {
      rfcVerifier(rfcHmacKey).verify(rfcEs256Token)
    }
  }

  test("an RSA public key is never used as an HMAC secret") {
    // The classic confusion attack: HMAC the input with the bytes of the server's RSA public key
    val forgedHeader = enc("""{"alg":"HS256"}""")
    val input        = s"${forgedHeader}.${rfcPayload}"
    val mac = wvlet.uni.util.Sha256.hmac(rfcRsaKey.modulus.toByteArray, input.getBytes("US-ASCII"))
    failsWith(JwtErrorCode.NoMatchingKey) {
      rfcVerifier(rfcRsaKey).verify(s"${input}.${Base64.encodeUrl(mac)}")
    }
  }

  test("alg none and unknown algorithms are refused") {
    val payload = """{"iss":"joe","exp":1300819380}"""
    failsWith(JwtErrorCode.UnsupportedAlgorithm) {
      rfcVerifier(rfcHmacKey).verify(s"${enc("""{"alg":"none"}""")}.${enc(payload)}.")
    }
    failsWith(JwtErrorCode.UnsupportedAlgorithm) {
      rfcVerifier(rfcHmacKey).verify(unsigned("""{"alg":"none"}""", payload))
    }
    failsWith(JwtErrorCode.UnsupportedAlgorithm) {
      rfcVerifier(rfcHmacKey).verify(unsigned("""{"alg":"HS512"}""", payload))
    }
    failsWith(JwtErrorCode.UnsupportedAlgorithm) {
      rfcVerifier(rfcHmacKey).verify(unsigned("""{"typ":"JWT"}""", payload))
    }
    failsWith(JwtErrorCode.UnsupportedAlgorithm) {
      rfcVerifier(rfcHmacKey).verify(unsigned("""{"alg":"HS256","crit":["exp"]}""", payload))
    }
  }

  test("tampered tokens fail the signature check") {
    val parts    = rfcRs256Token.split('.')
    val tampered = s"${parts(0)}.${enc("""{"iss":"joe","exp":9999999999}""")}.${parts(2)}"
    failsWith(JwtErrorCode.InvalidSignature) {
      rfcVerifier(rfcRsaKey).verify(tampered)
    }
    val es = rfcEs256Token.split('.')
    failsWith(JwtErrorCode.InvalidSignature) {
      rfcVerifier(rfcEcKey).verify(
        s"${es(0)}.${enc("""{"iss":"joe","exp":9999999999}""")}.${es(2)}"
      )
    }
    // r = 0 and s = 0 are out of range
    failsWith(JwtErrorCode.InvalidSignature) {
      rfcVerifier(rfcEcKey).verify(s"${es(0)}.${es(1)}.${Base64.encodeUrl(new Array[Byte](64))}")
    }
    failsWith(JwtErrorCode.InvalidSignature) {
      val hs = rfcHs256Token.split('.')
      rfcVerifier(rfcHmacKey).verify(s"${hs(0)}.${hs(1)}.e${hs(2).drop(1)}")
    }
  }

  test("malformed tokens") {
    val payload = """{"iss":"joe","exp":1300819380}"""
    Seq(
      "",
      "abc",
      "a.b",
      "a.b.c.d",
      s"${enc("""{"alg":"HS256"}""")}.${enc(payload)}=.AAAA",
      s"${enc("not json")}.${enc(payload)}.AAAA",
      s"${enc("""["alg"]""")}.${enc(payload)}.AAAA",
      s"${enc("""{"alg":"HS256","alg":"none"}""")}.${enc(payload)}.AAAA",
      s"${enc("""{"alg":"HS256","kid":1}""")}.${enc(payload)}.AAAA"
    ).foreach { t =>
      failsWith(JwtErrorCode.Malformed) {
        rfcVerifier(rfcHmacKey).verify(t)
      }
    }
    failsWith(JwtErrorCode.Malformed) {
      verifier.withMaxTokenLength(100).verify(token())
    }
    // Duplicate claim names, signed correctly
    failsWith(JwtErrorCode.Malformed) {
      verifier.verify(JwtSigner.hs256(secret, JSONObject(baseClaims :+ ("exp" -> JSONLong(now)))))
    }
  }

  test("claims of a verified token") {
    val jwt = verifier.verify(
      token("aud" -> JSONArray(IndexedSeq(JSONString("other"), JSONString("wvlet"))))
    )
    jwt.issuer shouldBe Some("https://idp.example.com")
    jwt.subject shouldBe Some("user-1")
    jwt.audience shouldBe Seq("other", "wvlet")
    jwt.issuedAt shouldBe Some(Instant.ofEpochSecond(now - 10))
    jwt.keyId shouldBe None
  }

  test("custom claims") {
    val jwt = verifier.verify(
      token(
        "email"  -> JSONString("alice@example.com"),
        "groups" -> JSONArray(IndexedSeq(JSONString("analysts"), JSONString("admins")))
      )
    )
    jwt.stringClaim("email") shouldBe Some("alice@example.com")
    jwt.stringsClaim("groups") shouldBe Seq("analysts", "admins")
    jwt.stringClaim("groups") shouldBe None
    jwt.stringsClaim("missing") shouldBe Seq.empty
  }

  test("exp is required and checked with the clock skew") {
    failsWith(JwtErrorCode.Expired) {
      verifier.verify(removing("exp"))
    }
    failsWith(JwtErrorCode.Expired) {
      verifier.verify(token("exp" -> JSONLong(now - 61)))
    }
    verifier.verify(token("exp" -> JSONLong(now - 59))).subject shouldBe Some("user-1")
    failsWith(JwtErrorCode.Expired) {
      verifier.withClockSkewSeconds(0).verify(token("exp" -> JSONLong(now)))
    }
    // Fractional numeric dates are allowed
    verifier.verify(token("exp" -> JSONDouble(now + 1.5))).subject shouldBe Some("user-1")
    failsWith(JwtErrorCode.Malformed) {
      verifier.verify(token("exp" -> JSONString("tomorrow")))
    }
    failsWith(JwtErrorCode.Malformed) {
      verifier.verify(token("exp" -> JSONDouble(1e19)))
    }
    failsWith(JwtErrorCode.Malformed) {
      verifier.verify(token("iat" -> JSONLong(-1)))
    }
  }

  test("nbf and iat in the future") {
    failsWith(JwtErrorCode.NotYetValid) {
      verifier.verify(token("nbf" -> JSONLong(now + 120)))
    }
    verifier.verify(token("nbf" -> JSONLong(now + 30))).subject shouldBe Some("user-1")
    failsWith(JwtErrorCode.NotYetValid) {
      verifier.verify(token("iat" -> JSONLong(now + 120)))
    }
  }

  test("issuer") {
    failsWith(JwtErrorCode.InvalidIssuer) {
      verifier.verify(token("iss" -> JSONString("https://evil.example.com")))
    }
    failsWith(JwtErrorCode.InvalidIssuer) {
      verifier.verify(removing("iss"))
    }
    verifier
      .noIssuerCheck()
      .verify(token("iss" -> JSONString("https://other.example.com")))
      .issuer shouldBe Some("https://other.example.com")
  }

  test("audience") {
    failsWith(JwtErrorCode.InvalidAudience) {
      verifier.verify(token("aud" -> JSONString("another-app")))
    }
    failsWith(JwtErrorCode.InvalidAudience) {
      verifier.verify(removing("aud"))
    }
    verifier.withAudience("a", "wvlet").verify(token()).audience shouldBe Seq("wvlet")
    verifier.noAudienceCheck().verify(removing("aud")).audience shouldBe Seq.empty
  }

  test("issuer and audience checks need an expected value") {
    intercept[IllegalStateException] {
      Jwt.verifier.withKeys(secret).withAudience("wvlet").verify(token())
    }
    intercept[IllegalStateException] {
      Jwt.verifier.withKeys(secret).withIssuer("https://idp.example.com").verify(token())
    }
  }

  test("kid selects the key") {
    val k1 = JwtKey.hs256(Array.fill[Byte](32)(1), keyId = Some("k1"))
    val k2 = JwtKey.hs256(Array.fill[Byte](32)(2), keyId = Some("k2"))
    val t2 = JwtSigner.hs256(k2, JSONObject(baseClaims))
    val v  = verifier.withKeys(k1, k2)
    v.verify(t2).keyId shouldBe Some("k2")
    failsWith(JwtErrorCode.NoMatchingKey) {
      verifier.withKeys(k1).verify(t2)
    }
    // A kid is quoted and cut, so it can't forge log lines
    val longKid = JwtKey.hs256(Array.fill[Byte](32)(2), keyId = Some("x\r\n" * 100))
    val e       =
      failsWith(JwtErrorCode.NoMatchingKey) {
        verifier.withKeys(k1).verify(JwtSigner.hs256(longKid, JSONObject(baseClaims)))
      }
    e.getMessage.exists(c => c == '\r' || c == '\n') shouldBe false
    (e.getMessage.length < 200) shouldBe true
    // A key without kid matches any kid
    val anyKid = JwtKey.hs256(Array.fill[Byte](32)(2))
    verifier.withKeys(anyKid).verify(t2).keyId shouldBe Some("k2")
  }

  test("weak or invalid keys are refused") {
    failsWith(JwtErrorCode.InvalidKey) {
      JwtKey.hs256(new Array[Byte](31))
    }
    failsWith(JwtErrorCode.InvalidKey) {
      JwtKey.rs256(BigInteger.ONE.shiftLeft(1023).add(BigInteger.ONE), b64("AQAB"))
    }
    failsWith(JwtErrorCode.InvalidKey) {
      JwtKey.rs256(rfcRsaKey.modulus, BigInteger.valueOf(4))
    }
    failsWith(JwtErrorCode.InvalidKey) {
      JwtKey.es256(rfcEcKey.x, rfcEcKey.y.add(BigInteger.ONE))
    }
    failsWith(JwtErrorCode.InvalidKey) {
      JwtKey.es256(rfcEcKey.x.add(EcdsaP256.p), rfcEcKey.y)
    }
  }

  test("toString and errors never show secrets or tokens") {
    val raw = "0123456789abcdef0123456789abcdef"
    JwtKey.hs256(raw.getBytes("UTF-8"), Some("k")).toString shouldBe "JwtKey.Hs256(****, kid=k)"
    verifier.toString shouldNotContain raw
    val t   = token()
    val jwt = verifier.verify(t)
    jwt.toString shouldBe "Jwt(HS256, iss=https://idp.example.com, sub=user-1)"
    val e =
      failsWith(JwtErrorCode.InvalidAudience) {
        verifier.withAudience("x").verify(t)
      }
    e.getMessage shouldNotContain t.split('.')(1)
    rfcRsaKey.toString shouldBe "JwtKey.Rs256(2048 bits)"
  }

end JwtTest
