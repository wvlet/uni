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

import wvlet.uni.cloud.storage.*

import wvlet.uni.util.Sha256

import wvlet.uni.test.UniTest

import java.math.BigInteger
import java.util.Base64

class RsaTest extends UniTest:
  private def b64(s: String): BigInteger = BigInteger(1, Base64.getUrlDecoder.decode(s))

  // RFC 7515 Appendix A.2: JWS using RSASSA-PKCS1-v1_5 SHA-256
  private val rfcKey = RsaPrivateKey(
    modulus = b64(
      "ofgWCuLjybRlzo0tZWJjNiuSfb4p4fAkd_wWJcyQoTbji9k0l8W26mPddxHmfHQp-Vaw-4qPCJrcS2mJPMEzP1Pt0Bm4d4QlL-yRT-SFd2lZS-pCgNMsD1W_YpRPEwOWvG6b32690r2jZ47soMZo9wGzjb_7OMg0LOL-bSf63kpaSHSXndS5z5rexMdbBYUsLA9e-KXBdQOS-UTo7WTBEMa2R2CapHg665xsmtdVMTBQY4uDZlxvb3qCo5ZwKh9kG4LT6_I5IhlJH7aGhyxXFvUK-DWNmoudF8NAco9_h9iaGNj8q2ethFkMLs91kzk2PAcDTW9gb54h4FRWyuXpoQ"
    ),
    publicExponent = b64("AQAB"),
    privateExponent = b64(
      "Eq5xpGnNCivDflJsRQBXHx1hdR1k6Ulwe2JZD50LpXyWPEAeP88vLNO97IjlA7_GQ5sLKMgvfTeXZx9SE-7YwVol2NXOoAJe46sui395IW_GO-pWJ1O0BkTGoVEn2bKVRUCgu-GjBVaYLU6f3l9kJfFNS3E0QbVdxzubSu3Mkqzjkn439X0M_V51gfpRLI9JYanrC4D4qAdGcopV_0ZHHzQlBjudU2QvXt4ehNYTCBr6XCLQUShb1juUO1ZdiYoFaFQT5Tw8bGUl_x_jTj3ccPDVZFD9pIuhLhBOneufuBiB4cS98l2SR_RQyGWSeWjnczT0QU91p1DhOVRuOopznQ"
    ),
    p = b64(
      "4BzEEOtIpmVdVEZNCqS7baC4crd0pqnRH_5IB3jw3bcxGn6QLvnEtfdUdiYrqBdss1l58BQ3KhooKeQTa9AB0Hw_Py5PJdTJNPY8cQn7ouZ2KKDcmnPGBY5t7yLc1QlQ5xHdwW1VhvKn-nXqhJTBgIPgtldC-KDV5z-y2XDwGUc"
    ),
    q = b64(
      "uQPEfgmVtjL0Uyyx88GZFF1fOunH3-7cepKmtH4pxhtCoHqpWmT8YAmZxaewHgHAjLYsp1ZSe7zFYHj7C6ul7TjeLQeZD_YwD66t62wDmpe_HlB-TnBA-njbglfIsRLtXlnDzQkv5dTltRJ11BKBBypeeF6689rjcJIDEz9RWdc"
    ),
    dp = b64(
      "BwKfV3Akq5_MFZDFZCnW-wzl-CCo83WoZvnLQwCTeDv8uzluRSnm71I3QCLdhrqE2e9YkxvuxdBfpT_PI7Yz-FOKnu1R6HsJeDCjn12Sk3vmAktV2zb34MCdy7cpdTh_YVr7tss2u6vneTwrA86rZtu5Mbr1C1XsmvkxHQAdYo0"
    ),
    dq = b64(
      "h_96-mK1R_7glhsum81dZxjTnYynPbZpHziZjeeHcXYsXaaMwkOlODsWa7I9xXDoRwbKgB719rrmI2oKr6N3Do9U0ajaHF-NKJnwgjMd2w9cjz3_-kyNlxAr2v4IKhGNpmM5iIgOS1VZnOZ68m6_pbLBSp3nssTdlqvd0tIiTHU"
    ),
    qInv = b64(
      "IYd7DHOhrWvxkwPQsRM2tOgrjbcrfvtQJipd-DlcxyVuuM9sQLdgjVk2oy26F0EmpScGLq2MowX7fhd_QJQ3ydy5cY7YIBi87w93IKLEdfnbJtoOPLUW0ITrJReOgo1cq9SbsxYawBgfp_gh6A5603k2-ZQwVK0JKSHuLFkuQ3U"
    )
  )

  private val signingInput =
    "eyJhbGciOiJSUzI1NiJ9.eyJpc3MiOiJqb2UiLA0KICJleHAiOjEzMDA4MTkzODAsDQogImh0dHA6Ly9leGFtcGxlLmNvbS9pc19yb290Ijp0cnVlfQ"

  private val expectedSignature =
    "cC4hiUPoj9Eetdgtv3hF80EGrhuB__dzERat0XF9g2VtQgr9PJbu3XOiZj5RZmh7AAuHIm4Bh-0Qc_lF5YKt_O8W2Fp5jujGbds9uJdbF9CUAr7t1dnZcAcQjbKBYNX4BAynRFdiuB--f_nZLgrnbyTyWzO75vRK5h6xBArLIARNPvkSjtQBMHlb1L07Qe7K0GarZRmB_eSN9383LcOLn6_dO--xi12jzDwusC-eOkHWEsqtFZESc6BfI7noOPqvhJ1phCnvWh6IeYI2w9QOYEUipUTI8np6LbgGY9Fs98rqVt5AXLIhWkWywlVmtVrBp0igcN_IoypGlUPQGe77Rw"

  test("RFC 7515 A.2 RS256 signature") {
    val sig = Rsa.signSha256(rfcKey, signingInput.getBytes("UTF-8"))
    wvlet.uni.util.Base64.encodeUrl(sig) shouldBe expectedSignature
  }

  test("signing twice gives the same signature despite blinding") {
    val a = Rsa.signSha256(rfcKey, "hello".getBytes("UTF-8"))
    val b = Rsa.signSha256(rfcKey, "hello".getBytes("UTF-8"))
    a.toSeq shouldBe b.toSeq
    Rsa.verifySha256(rfcKey.modulus, rfcKey.publicExponent, "hello".getBytes("UTF-8"), a) shouldBe
      true
    Rsa.verifySha256(rfcKey.modulus, rfcKey.publicExponent, "hellO".getBytes("UTF-8"), a) shouldBe
      false
  }

  test("verify rejects signatures of the wrong length or not below the modulus") {
    val msg = "hello".getBytes("UTF-8")
    val sig = Rsa.signSha256(rfcKey, msg)
    Rsa.verifySha256(rfcKey.modulus, rfcKey.publicExponent, msg, sig.drop(1)) shouldBe false
    Rsa.verifySha256(rfcKey.modulus, rfcKey.publicExponent, msg, Array(0.toByte) ++ sig) shouldBe
      false
    // s + n has the same value mod n, so it must be refused rather than reduced
    val tooLarge = sig.clone()
    java.util.Arrays.fill(tooLarge, 0xff.toByte)
    Rsa.verifySha256(rfcKey.modulus, rfcKey.publicExponent, msg, tooLarge) shouldBe false
  }

  test("toString hides the key") {
    rfcKey.toString shouldBe "RsaPrivateKey(2048 bits, ****)"
  }

  test("reject malformed PEM") {
    val e1 = intercept[CloudException] {
      Rsa.parsePem("not a key")
    }
    e1.code shouldBe CloudErrorCode.InvalidCredentials
    val e2 = intercept[CloudException] {
      Rsa.parsePem("-----BEGIN PRIVATE KEY-----\nMAA=\n-----END PRIVATE KEY-----")
    }
    e2.code shouldBe CloudErrorCode.InvalidCredentials
    val e3 = intercept[CloudException] {
      Rsa.parsePem("-----BEGIN PRIVATE KEY-----\nMIIBAAAA\n-----END PRIVATE KEY-----")
    }
    e3.code shouldBe CloudErrorCode.InvalidCredentials
  }

end RsaTest
