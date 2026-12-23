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
package wvlet.uni.cloud.unity

import wvlet.uni.cloud.CloudErrorCode
import wvlet.uni.cloud.CloudException
import wvlet.uni.cloud.parquet.ParquetDataset
import wvlet.uni.cloud.parquet.ParquetDatasetOptions
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.TestFiles
import wvlet.uni.cloud.storage.AzureObjectStore
import wvlet.uni.cloud.storage.GcsObjectStore
import wvlet.uni.cloud.storage.S3ObjectStore
import wvlet.uni.cloud.storage.StorageErrorCode
import wvlet.uni.cloud.storage.StorageException
import wvlet.uni.cloud.storage.VendedStorage
import wvlet.uni.http.Request
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.test.UniTest

class UnityCatalogTest extends UniTest:
  FileSystemInit.init()

  private def fakeWithTables(): FakeUnityCatalog =
    val fake = FakeUnityCatalog()
    fake.addTable("main.sales.events", Some("DELTA"), Some("s3://bucket/delta/partitioned"))
    fake.addTable("main.sales.raw", Some("PARQUET"), Some("s3://bucket/delta/partitioned/"))
    fake.addTable("main.sales.orders_view", None, None, tableType = "VIEW")
    fake.addTable("main.sales.csv", Some("CSV"), Some("s3://bucket/csv"))
    fake.addTable("main.sales.gcs", Some("DELTA"), Some("gs://gbucket/delta/partitioned"))
    fake.addTable(
      "main.sales.azure",
      Some("DELTA"),
      Some("abfss://ctr@acct.dfs.core.windows.net/delta/partitioned")
    )
    fake.addTable("main.sales.dv", Some("DELTA"), Some("s3://bucket/delta/dv"))
    // Tables of the Iceberg REST fake, in namespace `a`
    fake.addTable(
      "main.a.events",
      Some("ICEBERG"),
      Some("s3://bucket/iceberg/events"),
      tableType = "MANAGED"
    )
    fake.addTable(
      "main.a.sales",
      Some("DELTA"),
      Some("s3://bucket/uniform/sales"),
      Map(
        "delta.universalFormat.enabledFormats" -> "iceberg",
        "delta.enableIcebergCompatV2"          -> "true"
      )
    )
    fake

  end fakeWithTables

  private def catalogOf(
      fake: FakeUnityCatalog,
      f: UnityCatalogConfig => UnityCatalogConfig = identity,
      clock: () => Long = () => System.currentTimeMillis()
  ): UnityCatalog = UnityCatalog(
    f(UnityCatalogConfig().withUri(fake.base).withHttpClient(fake.httpClient)),
    clock
  )

  private def ids(ds: ParquetDataset): Seq[Long] =
    try ds.readRows().map(_("id").asInstanceOf[Long]).toSeq.sorted
    finally ds.close()

  // The live rows of the `partitioned` fixture: id 2 was deleted
  private val liveIds = Seq(1L, 3L, 4L, 5L, 6L)

  test("list catalogs, schemas, and tables across pages") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake)
    try
      uc.listCatalogs().map(_.name) shouldBe Seq("main", "dev", "sandbox")
      fake.catalogRequests.last.getQueryParam("page_token") shouldBe Some("p2")
      uc.listCatalogs().head.comment shouldBe Some("c main")
      uc.listSchemas("main").map(_.fullName) shouldBe Seq("main.sales", "main.a", "main.ops")
      uc.listTables("main", "sales").map(_.name) shouldBe
        Seq("azure", "csv", "dv", "events", "gcs", "orders_view", "raw")
      uc.listTables("main", "ops") shouldBe Seq.empty
    finally
      uc.close()
  }

  test("send max_results with a page size, and the API path is optional in the URI") {
    val fake = fakeWithTables()
    val uc   = UnityCatalog(
      UnityCatalogConfig()
        .withUri(s"${fake.base}/api/2.1/unity-catalog/")
        .withHttpClient(fake.httpClient)
        .withPageSize(1)
    )
    try
      uc.listCatalogs().size shouldBe 3
      val listings = fake.catalogRequests.filter(_.path.endsWith("/catalogs"))
      listings.size shouldBe 3
      listings.forall(_.getQueryParam("max_results").contains("1")) shouldBe true
    finally
      uc.close()
  }

  test("get a table with its format, location, id, and columns") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake)
    try
      val t = uc.getTable("main", "sales", "events")
      t.fullName shouldBe "main.sales.events"
      t.tableId shouldBe Some("id-main.sales.events")
      t.dataSourceFormat shouldBe Some("DELTA")
      t.storageLocation shouldBe Some("s3://bucket/delta/partitioned")
      t.tableType shouldBe Some("EXTERNAL")
      t.columns.map(_.name) shouldBe Seq("id", "dt")
      t.columns.head.nullable shouldBe false
      t.columns(1).partitionIndex shouldBe Some(0)
      t.isUniformIceberg shouldBe false
      uc.getTable("main.a.sales").isUniformIceberg shouldBe true
      uc.getTable("main.sales.orders_view").storageLocation shouldBe None
    finally
      uc.close()
  }

  test("tableExists uses the exists call, and get table on servers without it") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake)
    try
      uc.tableExists("main.sales.events") shouldBe true
      uc.tableExists("main.sales.missing") shouldBe false
      fake.catalogRequests.last.path shouldContain "/exists"

      fake.hasExistsEndpoint = false
      uc.tableExists("main.sales.events") shouldBe true
      uc.tableExists("main.sales.missing") shouldBe false
    finally
      uc.close()
  }

  test("map errors to CloudException with the server's error_code and message") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake)
    try
      val e = intercept[CloudException](uc.getTable("main.sales.missing"))
      e.code shouldBe CloudErrorCode.NotFound
      e.statusCode shouldBe Some(404)
      e.getMessage shouldContain "TABLE_DOES_NOT_EXIST"
      e.getMessage shouldContain "Table 'main.sales.missing' does not exist."

      val c = intercept[CloudException](uc.listSchemas("nope"))
      c.code shouldBe CloudErrorCode.NotFound
      c.getMessage shouldContain "CATALOG_DOES_NOT_EXIST"
    finally
      uc.close()
  }

  test("send a bearer token, and refuse one over plain HTTP") {
    val fake = fakeWithTables()
    fake.acceptedTokens = Some(Set("dapi-pat"))
    val uc = catalogOf(fake, _.withToken("dapi-pat"))
    try
      uc.listCatalogs().size shouldBe 3
      fake.catalogRequests.forall(_.header("Authorization").contains("Bearer dapi-pat")) shouldBe
        true
      uc.toString.contains("dapi-pat") shouldBe false
    finally
      uc.close()

    val denied = catalogOf(fake, _.withToken("wrong"))
    try
      val e = intercept[CloudException](denied.listCatalogs())
      e.code shouldBe CloudErrorCode.AccessDenied
      e.getMessage shouldContain "UNAUTHENTICATED"
    finally
      denied.close()

    val e = intercept[CloudException] {
      UnityCatalog(UnityCatalogConfig().withUri("http://uc.example.com").withToken("t"))
    }
    e.code shouldBe CloudErrorCode.InvalidConfig
    // Loopback HTTP is fine, with or without a token
    UnityCatalog(UnityCatalogConfig().withUri("http://localhost:8080").withToken("t")).close()
    UnityCatalog(UnityCatalogConfig().withUri("http://localhost:8080")).close()
  }

  test("OAuth M2M: Basic client auth, refresh before expiry, and once after a 401") {
    val fake = fakeWithTables()
    fake.acceptedTokens = Some(Set.empty)
    var now = 1_000_000L
    val uc  = catalogOf(fake, _.withOAuthM2M("client", "s3cret"), () => now)
    try
      uc.listCatalogs()
      uc.listSchemas("main")
      fake.tokensIssued shouldBe 1
      val tokenReq = fake.requests.find(_.path.endsWith("/oidc/v1/token")).get
      val form     = Request.parseQueryString(tokenReq.content.toContentString)
      form("grant_type") shouldBe Seq("client_credentials")
      form("scope") shouldBe Seq("all-apis")
      form.contains("client_secret") shouldBe false
      tokenReq.header("Authorization").exists(_.startsWith("Basic ")) shouldBe true
      fake.catalogRequests.last.header("Authorization") shouldBe Some("Bearer t1")

      // Within a minute of expiry, a new token is fetched before the call
      now += 3600 * 1000L - 30 * 1000L
      uc.listSchemas("main")
      fake.tokensIssued shouldBe 2
      fake.catalogRequests.last.header("Authorization") shouldBe Some("Bearer t2")

      // A revoked token: one new token and one retry
      fake.revoked += "t2"
      uc.listSchemas("main").size shouldBe 3
      fake.tokensIssued shouldBe 3
      fake.catalogRequests.last.header("Authorization") shouldBe Some("Bearer t3")
      uc.toString.contains("s3cret") shouldBe false
    finally
      uc.close()
  }

  test("OAuth M2M failures name the error code but not the secret or description") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake, _.withOAuthM2M("client", "s3cret-guess"))
    try
      val e = intercept[CloudException](uc.listCatalogs())
      e.code shouldBe CloudErrorCode.InvalidCredentials
      e.getMessage shouldContain "invalid_client"
      e.getMessage.contains("s3cret") shouldBe false
      e.getMessage.contains("authentication failed") shouldBe false
    finally
      uc.close()
  }

  test("read a Delta table from S3 with temporary credentials") {
    val fake = fakeWithTables()
    fake.vendExpiresAt = System.currentTimeMillis() + 3600 * 1000L
    val uc = catalogOf(fake, _.withS3Region("us-west-2"))
    try
      ids(uc.dataset("main.sales.events")) shouldBe liveIds
      fake.vendBodies.head shouldContain "\"table_id\":\"id-main.sales.events\""
      fake.vendBodies.head shouldContain "\"operation\":\"READ\""
      fake.s3Requests.nonEmpty shouldBe true
      fake
        .s3Requests
        .forall(_.uri.startsWith("https://bucket.s3.us-west-2.amazonaws.com/")) shouldBe true
      fake
        .s3Requests
        .forall(_.header("Authorization").exists(_.contains("Credential=ASIAUC1/"))) shouldBe true
      fake.s3Requests.forall(_.header("x-amz-security-token").contains("uc-token-1")) shouldBe true
      fake.s3Requests.head.header("Authorization").get shouldContain "/us-west-2/s3/aws4_request"
    finally
      uc.close()
  }

  test("find the region of the bucket when none is set") {
    val fake = fakeWithTables()
    fake.bucketRegion = Some("eu-west-3")
    val uc = catalogOf(fake)
    try
      ids(uc.dataset("main.sales.events")) shouldBe liveIds
      val (right, wrong) = fake.s3Requests.partition(_.uri.contains(".s3.eu-west-3.amazonaws.com/"))
      wrong.size shouldBe 1
      right.forall(
        _.header("Authorization").exists(_.contains("/eu-west-3/s3/aws4_request"))
      ) shouldBe true
    finally
      uc.close()
    // A region the user set isn't changed
    val fixed = catalogOf(fake, _.withS3Region("us-west-2"))
    try
      intercept[StorageException] {
        fixed.dataset("main.sales.events")
      }.code shouldBe StorageErrorCode.WrongRegion
    finally fixed.close()
  }

  test("read a Delta table at an older version") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake, _.withS3Region("us-west-2"))
    try
      // Version 1 is before the delete of id 2
      ids(
        uc.dataset("main.sales.events", ParquetDatasetOptions.default.withVersion(1))
      ) shouldContain 2L
    finally uc.close()
  }

  test("read a Parquet table as its files, even with a _delta_log folder") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake, _.withS3Region("us-west-2"))
    try ids(uc.dataset("main.sales.raw")) shouldBe Seq(1L, 1L, 2L, 3L, 3L, 4L, 5L, 6L)
    finally uc.close()
  }

  test("fetch temporary credentials again before they expire, and never fall back") {
    val fake = fakeWithTables()
    var now  = 1_000_000L
    fake.vendExpiresAt = now + 3600 * 1000L
    val uc = catalogOf(fake, _.withS3Region("us-west-2"), () => now)
    try
      val vended = uc.storeOf(uc.getTable("main.sales.events")).get
      try
        val provider = vended.store.asInstanceOf[S3ObjectStore].config.credentials
        provider.name shouldBe "unity-catalog-vended"
        provider.credentials.get.accessKeyId shouldBe "ASIAUC1"
        provider.credentials.get.accessKeyId shouldBe "ASIAUC1"
        // Within 5 minutes of expiry: new credentials
        now = fake.vendExpiresAt - 4 * 60 * 1000L
        fake.vendExpiresAt = now + 3600 * 1000L
        provider.credentials.get.accessKeyId shouldBe "ASIAUC2"
        fake.vendedCount shouldBe 2

        // A refresh that vends nothing fails
        now = fake.vendExpiresAt
        fake.vendNothing = true
        val e = intercept[CloudException](provider.credentials)
        e.code shouldBe CloudErrorCode.NoCredentials
        e.getMessage shouldContain "Unity Catalog"
      finally
        vended.store.close()
    finally
      uc.close()
  }

  test("a refused credential request names the server's reason") {
    val fake = fakeWithTables()
    fake.denyVending = true
    val uc = catalogOf(fake, _.withS3Region("us-west-2"))
    try
      val e = intercept[CloudException](uc.dataset("main.sales.events"))
      e.code shouldBe CloudErrorCode.AccessDenied
      e.statusCode shouldBe Some(403)
      e.getMessage shouldContain "PERMISSION_DENIED"
      e.getMessage shouldContain "not enabled on this metastore"
      fake.s3Requests shouldBe Vector.empty
    finally
      uc.close()
  }

  test("a GCP token becomes a GCS store") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake)
    try
      val vended = uc.storeOf(uc.getTable("main.sales.gcs")).get
      try
        vended.root shouldBe "gs://gbucket/delta/partitioned"
        val provider = vended.store.asInstanceOf[GcsObjectStore].config.credentials
        provider.get.accessToken.get.token shouldBe "ya29.vended1"
      finally
        vended.store.close()
    finally
      uc.close()
  }

  test("read absolute abfss:// paths of a Delta log in the table's own account and container") {
    val fake = fakeWithTables()
    val log  = "delta/partitioned/_delta_log/"
    val dir  = TestFiles.path("delta").resolve("partitioned/_delta_log")
    val logs = FileSystem.list(dir).filter(_.fileName.endsWith(".json"))

    def withRoot(root: String): Unit =
      fake.extraObjects =
        logs
          .map { f =>
            val text = FileSystem.readString(f)
            (log + f.fileName) ->
              text
                .replace("\"path\":\"", s"\"path\":\"${root}/delta/partitioned/")
                .getBytes("UTF-8")
          }
          .toMap

    val uc = catalogOf(fake)
    try
      for root <- Seq(
          "abfss://ctr@acct.dfs.core.windows.net",
          "ABFSS://ctr@ACCT.dfs.core.windows.net",
          "wasbs://ctr@acct.blob.core.windows.net"
        )
      do
        withRoot(root)
        ids(uc.dataset("main.sales.azure")) shouldBe liveIds
      // The same container name in another account holds other files
      for root <- Seq(
          "abfss://ctr@other.dfs.core.windows.net",
          "abfss://other@acct.dfs.core.windows.net"
        )
      do
        withRoot(root)
        intercept[ParquetException] {
          uc.dataset("main.sales.azure")
        }.getMessage shouldContain "not in the same"
      withRoot("abfss://ctr@acct.dfs.core.windows.net/x/%2e%2e")
      intercept[ParquetException] {
        uc.dataset("main.sales.azure")
      }.getMessage shouldContain "path segment"
    finally
      uc.close()
  }

  test("an Azure SAS reads abfss:// locations as az:// on the Blob endpoint") {
    VendedStorage.azureLocation("abfss://ctr@acct.dfs.core.windows.net/a/b") shouldBe
      Some(
        VendedStorage.AzureLocation(
          "acct",
          "acct.dfs.core.windows.net",
          "https://acct.blob.core.windows.net",
          "az://ctr/a/b"
        )
      )
    VendedStorage.azureLocation("wasbs://ctr@acct.blob.core.windows.net") shouldBe
      Some(
        VendedStorage.AzureLocation(
          "acct",
          "acct.blob.core.windows.net",
          "https://acct.blob.core.windows.net",
          "az://ctr"
        )
      )
    // Plain abfs:// still sends the SAS over HTTPS
    VendedStorage.azureLocation("abfs://ctr@acct.dfs.core.windows.net/a").map(_.endpoint) shouldBe
      Some("https://acct.blob.core.windows.net")
    VendedStorage.azureLocation("s3://bucket/a") shouldBe None

    val fake = fakeWithTables()
    val uc   = catalogOf(fake)
    try
      ids(uc.dataset("main.sales.azure")) shouldBe liveIds
      fake.azureRequests.nonEmpty shouldBe true
      fake.azureRequests.forall(_.uri.startsWith("https://acct.blob.core.windows.net/ctr")) shouldBe
        true
      fake.azureRequests.forall(_.uri.contains("sig=vendedsig1")) shouldBe true

      val vended = uc.storeOf(uc.getTable("main.sales.azure")).get
      try
        vended.store shouldMatch { case _: AzureObjectStore =>
        }
        vended
          .store
          .asInstanceOf[AzureObjectStore]
          .config
          .credentials
          .credentials
          .get
          .toString
          .contains("vendedsig") shouldBe false
      finally
        vended.store.close()
    finally
      uc.close()
  }

  test("read Iceberg and UniForm tables through the Iceberg REST endpoint with the same token") {
    val fake = fakeWithTables()
    fake.acceptedTokens = Some(Set.empty)
    val uc = catalogOf(fake, _.withOAuthM2M("client", "s3cret"))
    try
      val expected = (0L until 20L).filterNot(i => i % 4 == 1 || i == 12)
      ids(uc.dataset("main.a.events")) shouldBe expected
      ids(uc.dataset("main.a.sales")) shouldBe expected
      val config = fake.iceberg.requests.find(_.path.endsWith("/v1/config")).get
      config.getQueryParam("warehouse") shouldBe Some("main")
      fake.iceberg.requests.forall(_.header("Authorization").contains("Bearer t1")) shouldBe true
      fake.tokensIssued shouldBe 1
      (uc.icebergCatalog("main") eq uc.icebergCatalog("main")) shouldBe true
    finally
      uc.close()
  }

  test("views and unsupported formats throw Unsupported") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake)
    try
      val v = intercept[CloudException](uc.dataset("main.sales.orders_view"))
      v.code shouldBe CloudErrorCode.Unsupported
      v.getMessage shouldContain "VIEW"
      val c = intercept[CloudException](uc.dataset("main.sales.csv"))
      c.code shouldBe CloudErrorCode.Unsupported
      c.getMessage shouldContain "CSV"
    finally
      uc.close()
  }

  test("read a Delta table with deletion vectors, without its deleted rows") {
    // The `dv` fixture, written by Spark; see DeltaDeletionVectorReadTest
    val uc = catalogOf(fakeWithTables(), _.withS3Region("us-west-2"))
    try
      ids(uc.dataset("main.sales.dv")) shouldBe
        ((2L to 40L).filterNot(Set(7L, 8L, 21L, 23L, 25L, 27L, 29L, 38L, 40L)))
    finally uc.close()
  }

  test("a Delta table with column mapping fails and names the feature") {
    val fake = fakeWithTables()
    fake.addTable("main.sales.mapped", Some("DELTA"), Some("s3://bucket/delta/mapped"))
    val log =
      """{"protocol":{"minReaderVersion":3,"minWriterVersion":7,"readerFeatures":["deletionVectors","columnMapping"],"writerFeatures":["deletionVectors","columnMapping"]}}
        |{"metaData":{"id":"x","format":{"provider":"parquet","options":{}},"schemaString":"{\"type\":\"struct\",\"fields\":[{\"name\":\"id\",\"type\":\"long\",\"nullable\":true,\"metadata\":{}}]}","partitionColumns":[],"configuration":{},"createdTime":0}}
        |""".stripMargin
    fake.extraObjects = Map(
      "delta/mapped/_delta_log/00000000000000000000.json" -> log.getBytes("UTF-8")
    )
    val uc = catalogOf(fake, _.withS3Region("us-west-2"))
    try
      val e = intercept[ParquetException](uc.dataset("main.sales.mapped"))
      e.getMessage shouldContain "doesn't support: columnMapping"
    finally
      uc.close()
  }

  test("toString hides tokens, secrets, and vended credentials") {
    UnityCatalogConfig()
      .withUri("https://x")
      .withToken("dapi-secret")
      .toString
      .contains("dapi-secret") shouldBe false
    UnityCatalogConfig()
      .withUri("https://x")
      .withOAuthM2M("id", "m2m-secret")
      .toString
      .contains("m2m-secret") shouldBe false
  }

  test("a closed client refuses requests without fetching a token") {
    val fake = fakeWithTables()
    val uc   = catalogOf(fake, _.withOAuthM2M("client", "s3cret"))
    uc.close()
    intercept[IllegalStateException](uc.listCatalogs())
    fake.tokensIssued shouldBe 0
  }

end UnityCatalogTest
