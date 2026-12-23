package wvlet.uni.cloud.storage

import wvlet.uni.http.Http
import wvlet.uni.http.HttpAsyncChannel
import wvlet.uni.http.HttpChannel
import wvlet.uni.http.HttpChannelFactory
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.HttpMethod
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

class S3RegionTest extends UniTest:

  /** S3 with one bucket in `region`; a request elsewhere gets `status` and the region's name */
  private class FakeS3(region: String, status: HttpStatus = HttpStatus.MovedPermanently_301)
      extends HttpChannelFactory:
    var requests = Vector.empty[Request]

    private def answer(req: Request): Response =
      requests :+= req
      if req.uri.contains(s".s3.${region}.amazonaws.com/") then
        Response.ok.withBytesContent("data".getBytes("UTF-8")).setHeader("ETag", "e")
      else
        Response(status).setHeader("x-amz-bucket-region", region)

    def newChannel: HttpChannel =
      new HttpChannel:
        def send(req: Request, config: HttpClientConfig): Response = answer(req)
        override def close(): Unit                                 = ()

    def newAsyncChannel: HttpAsyncChannel =
      new HttpAsyncChannel:
        def send(req: Request, config: HttpClientConfig): Rx[Response] = Rx.single(answer(req))
        def sendStreaming(req: Request, config: HttpClientConfig): Rx[Array[Byte]] =
          throw NotImplementedError("not used")
        override def close(): Unit = ()

    def store(f: S3Config => S3Config = identity): S3ObjectStore = S3ObjectStore(
      f(
        S3Config()
          .withRegion("us-east-1")
          .withDetectRegion(true)
          .withCredentials("key", "secret")
          .withHttpClient(Http.client.withChannelFactory(this).noRetry)
      )
    )

  end FakeS3

  private val uri = ObjectUri.parse("s3://bucket/a")

  test("send a write again to the bucket's region, with its body") {
    for status <- Seq(HttpStatus.MovedPermanently_301, HttpStatus.BadRequest_400) do
      val s3    = FakeS3("eu-west-1", status)
      val store = s3.store()
      store.put(uri, "x".getBytes("UTF-8"), "text/plain")
      s3.requests.size shouldBe 2
      val sent = s3.requests.last
      sent.uri shouldBe "https://bucket.s3.eu-west-1.amazonaws.com/a"
      sent.content.toContentBytes.toSeq shouldBe "x".getBytes("UTF-8").toSeq
      sent.header("Authorization").get shouldContain "/eu-west-1/s3/aws4_request"
      // Later requests and signed URLs use the region right away
      store.head(uri).isDefined shouldBe true
      s3.requests.size shouldBe 3
  }

  for status <- Seq(HttpStatus.MovedPermanently_301, HttpStatus.BadRequest_400) do
    test(s"detect the region in async requests from a ${status.code} answer") {
      val s3    = FakeS3("eu-west-1", status)
      val store = s3.store()
      store
        .getAsync(uri)
        .map { bytes =>
          String(bytes, "UTF-8") shouldBe "data"
          s3.requests.size shouldBe 2
          val url = store.presign(uri, HttpMethod.GET, 60)
          url shouldContain "https://bucket.s3.eu-west-1.amazonaws.com/a?"
          url shouldContain "eu-west-1%2Fs3%2Faws4_request"
        }
    }

  test("fail with WrongRegion when detection is off, or an endpoint is set") {
    for f <- Seq[S3Config => S3Config](
        _.withDetectRegion(false),
        _.withEndpoint("https://gateway.test")
      )
    do
      val s3 = FakeS3("eu-west-1")
      intercept[StorageException] {
        s3.store(f).head(uri)
      }.code shouldBe StorageErrorCode.WrongRegion
      s3.requests.size shouldBe 1
  }

  test("send nothing to a host made from a region name that isn't one") {
    for region <- Seq("evil.test/", "x@evil.test#", "", "EU") do
      val s3 = FakeS3(region)
      intercept[StorageException] {
        s3.store().head(uri)
      }.code shouldBe StorageErrorCode.WrongRegion
      s3.requests.size shouldBe 1
  }

end S3RegionTest
