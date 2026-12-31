package wvlet.uni.ai

import wvlet.uni.http.HttpException
import wvlet.uni.http.HttpHeader
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Response
import wvlet.uni.test.UniTest

class LlmApiExceptionTest extends UniTest:

  private def errorOf(status: Int, body: String, headers: (String, String)*): LlmApiException =
    val response =
      headers.foldLeft(Response(HttpStatus.ofCode(status)).withJsonContent(body)) {
        case (r, (k, v)) =>
          r.addHeader(k, v)
      }
    LlmApiException.fromHttpException(HttpException.fromResponse(response)) match
      case e: LlmApiException =>
        e
      case other =>
        throw other

  test("a Gemini error has a numeric code and a status name") {
    val body = """{"error":{"code":429,"message":"Quota exceeded","status":"RESOURCE_EXHAUSTED"}}"""
    val e    = errorOf(429, body)
    e.statusCode shouldBe 429
    e.errorType shouldBe Some("RESOURCE_EXHAUSTED")
    e.getMessage shouldBe "429 RESOURCE_EXHAUSTED: Quota exceeded"
    e.body shouldBe body
    e.isRetryable shouldBe true
  }

  test("an Anthropic error has a type") {
    val e = errorOf(
      529,
      """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""
    )
    e.errorType shouldBe Some("overloaded_error")
    e.getMessage shouldBe "529 overloaded_error: Overloaded"
  }

  test("an OpenAI error has a type and a code") {
    val e = errorOf(
      400,
      """{"error":{"message":"No such model","type":"invalid_request_error","param":null,"code":"model_not_found"}}"""
    )
    e.errorType shouldBe Some("invalid_request_error")
    e.getMessage shouldBe "400 invalid_request_error: No such model"
  }

  test("a string code is the error type when the body has no type") {
    errorOf(400, """{"error":{"code":"bad_input","message":"bad"}}""").errorType shouldBe
      Some("bad_input")
  }

  test("a numeric code is the error type only when it adds to the HTTP status") {
    errorOf(400, """{"error":{"code":400,"message":"bad"}}""").errorType shouldBe None
    errorOf(502, """{"error":{"code":1234,"message":"bad"}}""").errorType shouldBe Some("1234")
  }

  test("a Bedrock error has its type in a header") {
    val e = errorOf(
      403,
      """{"message":"No access"}""",
      "x-amzn-ErrorType" -> "AccessDeniedException:http://internal"
    )
    e.errorType shouldBe Some("AccessDeniedException")
    e.getMessage shouldBe "403 AccessDeniedException: No access"
  }

  test("a body of another shape keeps the status and the body") {
    Seq(
      """{"error":"not found"}""",
      """{"error":{"message":{"text":"nested"}}}""",
      """{"message":42}""",
      """[1]""",
      "<html>Bad gateway</html>"
    ).foreach { body =>
      val e = errorOf(404, body)
      e.statusCode shouldBe 404
      e.errorType shouldBe None
      e.body shouldBe body
    }
    errorOf(404, """{"error":"not found"}""").getMessage shouldBe "404: not found"
  }

end LlmApiExceptionTest
