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
import wvlet.uni.cloud.iceberg.IcebergTableId
import wvlet.uni.cloud.parquet.ParquetDataset
import wvlet.uni.cloud.parquet.ParquetDatasetWriteOptions
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetTableFormat
import wvlet.uni.cloud.parquet.ParquetType
import wvlet.uni.cloud.parquet.ParquetWriteMode
import wvlet.uni.io.FileSystemInit
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.JSONObject
import wvlet.uni.surface.Surface
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

case class UcEvent(id: Long, name: String) derives Weaver

class UnityCatalogWriteTest extends UniTest:
  FileSystemInit.init()

  private def catalogOf(fake: FakeUnityCatalog): UnityCatalog = UnityCatalog(
    UnityCatalogConfig()
      .withUri(fake.base)
      .withHttpClient(fake.httpClient)
      .withS3Region("us-west-2")
  )

  private def events(ids: Long*): Seq[UcEvent] = ids.map(i => UcEvent(i, s"e${i}"))

  private def ids(ds: ParquetDataset): Seq[Long] =
    try ds.readRows().map(_("id").asInstanceOf[Long]).toSeq.sorted
    finally ds.close()

  private val eventSchema: ParquetSchema = ParquetSchema.fromSurface(Surface.of[UcEvent])

  private val iceberg = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)

  private val append = ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)

  /** A fake whose Iceberg endpoint has a `lake` namespace and vends keys for writes */
  private def icebergFake(): FakeUnityCatalog =
    val fake = FakeUnityCatalog()
    fake.iceberg.vend = true
    fake.iceberg.vendExpiresAt = System.currentTimeMillis() + 3600 * 1000L
    fake.iceberg.namespaces :+= Seq("lake")
    fake

  private def writes(fake: FakeUnityCatalog): Int = (fake.s3Requests ++ fake.iceberg.s3Requests)
    .count(r => r.method.toString == "PUT" || r.method.toString == "DELETE")

  test("create and drop a schema, and refuse dropping a non-empty one without force") {
    val fake = FakeUnityCatalog()
    val uc   = catalogOf(fake)
    try
      val s = uc.createSchema("main", "lake", Some("raw data"), Map("team" -> "data"))
      s.fullName shouldBe "main.lake"
      fake.createBodies.head shouldContain "\"comment\":\"raw data\""
      fake.createBodies.head shouldContain "\"team\":\"data\""
      uc.listSchemas("main").map(_.name) shouldContain "lake"

      uc.createTable("main.lake.t", eventSchema, "PARQUET", "s3://bucket/written/t")
      val e = intercept[CloudException](uc.dropSchema("main", "lake"))
      e.getMessage shouldContain "SCHEMA_NOT_EMPTY"
      uc.dropSchema("main", "lake", force = true)
      fake.schemas("main").contains("lake") shouldBe false
    finally
      uc.close()
  }

  test("createTable registers an external table with Unity Catalog column types") {
    val fake = FakeUnityCatalog()
    val uc   = catalogOf(fake)
    try
      val schema = ParquetSchema
        .builder("t")
        .required("id", ParquetType.INT64)
        .optional("dt", ParquetType.DATE)
        .optional("tags", ParquetType.list(ParquetType.STRING))
        .optional("price", ParquetType.decimal(10, 2))
        .build()
      val t = uc.createTable(
        "main.sales.t",
        schema,
        "parquet",
        "s3://bucket/written/t/",
        partitionBy = Seq("dt")
      )
      t.tableType shouldBe Some("EXTERNAL")
      t.dataSourceFormat shouldBe Some("PARQUET")
      t.storageLocation shouldBe Some("s3://bucket/written/t")
      t.columns.map(c => (c.name, c.typeName, c.typeText, c.nullable)) shouldBe
        Seq(
          ("id", "LONG", "bigint", false),
          ("dt", "DATE", "date", true),
          ("tags", "ARRAY", "array<string>", true),
          ("price", "DECIMAL", "decimal(10,2)", true)
        )
      t.columns.map(_.partitionIndex) shouldBe Seq(None, Some(0), None, None)
      val body    = JSON.parse(fake.createBodies.head).asInstanceOf[JSONObject]
      val columns = body.get("columns").get.asInstanceOf[JSON.JSONArray].v
      val tags    = columns(2).asInstanceOf[JSONObject].get("type_json").get
      JSON.parse(tags.asInstanceOf[JSON.JSONString].v).toJSON shouldBe
        """{"name":"tags","type":{"type":"array","elementType":"string","containsNull":false},"nullable":true,"metadata":{}}"""

      intercept[IllegalArgumentException](
        uc.createTable("main.sales.u", schema, "PARQUET", "s3://b/u", partitionBy = Seq("x"))
      )
      intercept[IllegalArgumentException](uc.createTable("main.u", schema, "PARQUET", "s3://b/u"))
    finally
      uc.close()
    end try
  }

  test("write an external Parquet table with READ_WRITE credentials, then overwrite it") {
    val fake = FakeUnityCatalog()
    fake.vendExpiresAt = System.currentTimeMillis() + 3600 * 1000L
    val uc = catalogOf(fake)
    try
      uc.createTable("main.sales.t", eventSchema, "PARQUET", "s3://bucket/written/t")
      uc.writeDataset("main.sales.t", events(1, 2))
      uc.writeDataset("main.sales.t", events(3), append)
      fake.vendBodies.nonEmpty shouldBe true
      fake.vendBodies.forall(_.contains("\"operation\":\"READ_WRITE\"")) shouldBe true
      fake
        .s3Requests
        .filter(_.method.toString == "PUT")
        .forall(_.header("Authorization").exists(_.contains("Credential=ASIAUC"))) shouldBe true
      ids(uc.dataset("main.sales.t")) shouldBe Seq(1L, 2L, 3L)

      uc.writeDataset(
        "main.sales.t",
        events(7),
        ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Overwrite)
      )
      ids(uc.dataset("main.sales.t")) shouldBe Seq(7L)

      // Records with the table's schema go through the same route
      val w = uc.newDatasetRecordWriter("main.sales.t", eventSchema, append)
      w.write(Map("id" -> 8L, "name" -> "e8"))
      w.close()
      ids(uc.dataset("main.sales.t")) shouldBe Seq(7L, 8L)
    finally
      uc.close()
  }

  test("a write whose columns don't match the table fails before writing") {
    val fake = FakeUnityCatalog()
    val uc   = catalogOf(fake)
    try
      uc.createTable("main.sales.t", eventSchema, "PARQUET", "s3://bucket/written/t")
      val other = ParquetSchema
        .builder("t")
        .required("id", ParquetType.INT32)
        .optional("name", ParquetType.STRING)
        .build()
      val e = intercept[CloudException](uc.newDatasetRecordWriter("main.sales.t", other))
      e.code shouldBe CloudErrorCode.InvalidConfig
      e.getMessage shouldContain "column id is bigint, but the rows have int"

      val extra = ParquetSchema
        .builder("t")
        .required("id", ParquetType.INT64)
        .optional("name", ParquetType.STRING)
        .optional("x", ParquetType.STRING)
        .build()
      intercept[CloudException](uc.newDatasetRecordWriter("main.sales.t", extra))
        .getMessage shouldContain "column x is not in the table"
      writes(fake) shouldBe 0
    finally
      uc.close()
  }

  test("refuse a Parquet write when Unity Catalog vends nothing or denies writing") {
    val fake = FakeUnityCatalog()
    val uc   = catalogOf(fake)
    try
      uc.createTable("main.sales.t", eventSchema, "PARQUET", "s3://bucket/written/t")
      fake.vendNothing = true
      // withS3Region alone must not make a store that signs with the user's own keys
      val e = intercept[CloudException](uc.writeDataset("main.sales.t", events(1)))
      e.code shouldBe CloudErrorCode.NoCredentials
      e.getMessage shouldContain "vended no storage credentials to write main.sales.t"
      fake.s3Requests shouldBe Vector.empty

      fake.vendNothing = false
      fake.denyWrites = true
      val denied = intercept[CloudException](uc.writeDataset("main.sales.t", events(1)))
      denied.code shouldBe CloudErrorCode.AccessDenied
      denied.getMessage shouldContain "MODIFY"
      denied.getMessage shouldContain "PERMISSION_DENIED"
      writes(fake) shouldBe 0
    finally
      uc.close()
  }

  test("refuse a write when the vended credentials don't fit the location's scheme") {
    val fake = FakeUnityCatalog()
    fake.vendGcsOnly = true
    val uc = catalogOf(fake)
    try
      uc.createTable("main.sales.t", eventSchema, "PARQUET", "s3://bucket/written/t")
      intercept[CloudException](uc.writeDataset("main.sales.t", events(1))).code shouldBe
        CloudErrorCode.NoCredentials
      fake.s3Requests shouldBe Vector.empty
    finally
      uc.close()
  }

  test("write a partitioned Parquet table by its Unity Catalog partition columns") {
    val fake = FakeUnityCatalog()
    fake.vendExpiresAt = System.currentTimeMillis() + 3600 * 1000L
    val uc = catalogOf(fake)
    try
      val schema = ParquetSchema
        .builder("t")
        .required("id", ParquetType.INT64)
        .optional("country", ParquetType.STRING)
        .build()
      uc.createTable(
        "main.sales.p",
        schema,
        "PARQUET",
        "s3://bucket/written/p",
        partitionBy = Seq("country")
      )
      val w = uc.newDatasetRecordWriter("main.sales.p", schema)
      w.write(Map("id" -> 1L, "country" -> "jp"))
      w.write(Map("id" -> 2L, "country" -> "us"))
      w.close()
      fake.extraObjects.keys.exists(_.startsWith("written/p/country=jp/")) shouldBe true
      fake.extraObjects.keys.exists(_.startsWith("written/p/country=us/")) shouldBe true

      val e = intercept[CloudException](
        uc.newDatasetRecordWriter(
          "main.sales.p",
          schema,
          ParquetDatasetWriteOptions.default.withPartitionBy("id")
        )
      )
      e.code shouldBe CloudErrorCode.InvalidConfig
      e.getMessage shouldContain "partitioned by (country)"
    finally
      uc.close()
    end try
  }

  test("write an external Delta table: the first write creates its log") {
    val fake = FakeUnityCatalog()
    fake.vendExpiresAt = System.currentTimeMillis() + 3600 * 1000L
    val uc = catalogOf(fake)
    try
      val schema = ParquetSchema
        .builder("t")
        .required("id", ParquetType.INT64)
        .optional("country", ParquetType.STRING)
        .build()
      uc.createTable(
        "main.sales.d",
        schema,
        "DELTA",
        "s3://bucket/written/d",
        partitionBy = Seq("country")
      )
      def write(rows: Seq[(Long, String)], opts: ParquetDatasetWriteOptions): Unit =
        val w = uc.newDatasetRecordWriter("main.sales.d", schema, opts)
        rows.foreach((id, c) => w.write(Map("id" -> id, "country" -> c)))
        w.close()
      write(Seq(1L -> "jp", 2L -> "us"), ParquetDatasetWriteOptions.default)
      write(Seq(3L -> "jp"), append)
      fake.vendBodies.forall(_.contains("\"operation\":\"READ_WRITE\"")) shouldBe true
      fake.extraObjects.keys.filter(_.startsWith("written/d/_delta_log/")).toSeq.sorted shouldBe
        Seq(
          "written/d/_delta_log/00000000000000000000.json",
          "written/d/_delta_log/00000000000000000001.json"
        )
      fake.extraObjects.keys.exists(_.startsWith("written/d/country=jp/")) shouldBe true
      ids(uc.dataset("main.sales.d")) shouldBe Seq(1L, 2L, 3L)

      write(
        Seq(9L -> "us"),
        ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Overwrite)
      )
      ids(uc.dataset("main.sales.d")) shouldBe Seq(9L)
    finally
      uc.close()
    end try
  }

  test("refuse a Delta write when Unity Catalog vends nothing") {
    val fake = FakeUnityCatalog()
    fake.vendNothing = true
    val uc = catalogOf(fake)
    try
      uc.createTable("main.sales.d", eventSchema, "DELTA", "s3://bucket/written/d")
      intercept[CloudException](uc.writeDataset("main.sales.d", events(1))).code shouldBe
        CloudErrorCode.NoCredentials
      writes(fake) shouldBe 0
    finally
      uc.close()
  }

  test("write a Delta table on S3-compatible storage at the endpoint Unity Catalog vends") {
    val fake = FakeUnityCatalog()
    fake.s3CompatibleKeys = Some(true)
    val uc = UnityCatalog(
      UnityCatalogConfig()
        .withUri(fake.base)
        .withHttpClient(fake.httpClient)
        .withS3ConditionalWrites(true)
    )
    try
      uc.createTable("main.sales.d", eventSchema, "DELTA", "s3://bucket/written/d")
      uc.writeDataset("main.sales.d", events(1, 2))
      uc.writeDataset("main.sales.d", events(3), append)
      ids(uc.dataset("main.sales.d")) shouldBe Seq(1L, 2L, 3L)
      fake.s3Requests.nonEmpty shouldBe true
      fake
        .s3Requests
        .forall(_.uri.startsWith(s"${FakeUnityCatalog.S3CompatibleEndpoint}/bucket")) shouldBe true
      fake.extraObjects.keys.filter(_.startsWith("written/d/_delta_log/")).size shouldBe 2
    finally
      uc.close()
  }

  test("refuse a Delta commit to vended S3-compatible storage without withS3ConditionalWrites") {
    val fake = FakeUnityCatalog()
    fake.s3CompatibleKeys = Some(true)
    val uc = catalogOf(fake)
    try
      uc.createTable("main.sales.d", eventSchema, "DELTA", "s3://bucket/written/d")
      val e = intercept[CloudException](uc.writeDataset("main.sales.d", events(1)))
      e.code shouldBe CloudErrorCode.Unsupported
      e.getMessage shouldContain "UnityCatalogConfig.withS3ConditionalWrites(true)"
      writes(fake) shouldBe 0
      // Plain Parquet files need no conditional create
      uc.createTable("main.sales.p", eventSchema, "PARQUET", "s3://bucket/written/p")
      uc.writeDataset("main.sales.p", events(1))
      ids(uc.dataset("main.sales.p")) shouldBe Seq(1L)
    finally
      uc.close()
  }

  test("refuse an S3-compatible endpoint vended without keys, for reads and writes") {
    val fake = FakeUnityCatalog()
    fake.s3CompatibleKeys = Some(false)
    val uc = catalogOf(fake)
    try
      uc.createTable("main.sales.d", eventSchema, "DELTA", "s3://bucket/written/d")
      val w = intercept[CloudException](uc.writeDataset("main.sales.d", events(1)))
      w.code shouldBe CloudErrorCode.NoCredentials
      w.getMessage shouldContain "static-key"
      intercept[CloudException](uc.dataset("main.sales.d")).code shouldBe
        CloudErrorCode.NoCredentials
      fake.s3Requests shouldBe Vector.empty
    finally
      uc.close()
  }

  test("refuse vended credentials with storage settings Uni doesn't read") {
    val fake = FakeUnityCatalog()
    fake.unknownLocationSettings = true
    val uc = catalogOf(fake)
    try
      uc.createTable("main.sales.d", eventSchema, "DELTA", "s3://bucket/written/d")
      val e = intercept[CloudException](uc.writeDataset("main.sales.d", events(1)))
      e.code shouldBe CloudErrorCode.Unsupported
      e.getMessage shouldContain "r2_compatible"
      intercept[CloudException](uc.dataset("main.sales.d")).code shouldBe CloudErrorCode.Unsupported
      fake.s3Requests shouldBe Vector.empty
    finally
      uc.close()
  }

  test("write credentials are fetched again before they expire") {
    val fake = FakeUnityCatalog()
    // Within 5 minutes of expiry, so every use asks again
    fake.vendExpiresAt = System.currentTimeMillis() + 60 * 1000L
    val uc = catalogOf(fake)
    try
      uc.createTable("main.sales.t", eventSchema, "PARQUET", "s3://bucket/written/t")
      uc.writeDataset("main.sales.t", events(1))
      (fake.vendedCount > 1) shouldBe true
      fake.vendBodies.forall(_.contains("\"operation\":\"READ_WRITE\"")) shouldBe true
    finally
      uc.close()
  }

  test("create a managed Iceberg table by writing, then append through Unity Catalog") {
    val fake = icebergFake()
    val uc   = catalogOf(fake)
    try
      uc.writeDataset("main.lake.events", events(1, 2), iceberg)
      val id = IcebergTableId.of("lake", "events")
      fake.iceberg.tableOf(Seq("lake"), "events").isDefined shouldBe true
      ids(uc.icebergCatalog("main").dataset(id)) shouldBe Seq(1L, 2L)

      // Unity Catalog now lists it as a managed Iceberg table
      fake.addTable(
        "main.lake.events",
        Some("ICEBERG"),
        Some("s3://bucket/wh/lake/events"),
        tableType = "MANAGED"
      )
      uc.writeDataset("main.lake.events", events(3), append)
      ids(uc.icebergCatalog("main").dataset(id)) shouldBe Seq(1L, 2L, 3L)
      fake
        .iceberg
        .s3Requests
        .filter(_.method.toString == "PUT")
        .forall(_.header("Authorization").exists(_.contains("Credential=ASIAVENDED"))) shouldBe true
    finally
      uc.close()
  }

  test("refuse an Iceberg write when the endpoint vends no credentials") {
    val fake = icebergFake()
    fake.iceberg.vend = false
    val uc = catalogOf(fake)
    try
      val e = intercept[CloudException](uc.writeDataset("main.lake.events", events(1), iceberg))
      e.code shouldBe CloudErrorCode.NoCredentials
      e.getMessage shouldContain "vended no storage credentials to write lake"
      fake.iceberg.s3Requests shouldBe Vector.empty
      writes(fake) shouldBe 0
    finally
      uc.close()
  }

  test("refuse managed Delta, UniForm, views, other formats, and missing tables before writing") {
    val fake = FakeUnityCatalog()
    fake.addTable("main.sales.ext", Some("DELTA"), Some("s3://bucket/written/ext"))
    fake.addTable(
      "main.sales.managed",
      Some("DELTA"),
      Some("s3://bucket/written/managed"),
      tableType = "MANAGED"
    )
    fake.addTable(
      "main.sales.uniform",
      Some("DELTA"),
      Some("s3://bucket/written/uniform"),
      Map("delta.universalFormat.enabledFormats" -> "iceberg")
    )
    fake.addTable("main.sales.v", None, None, tableType = "VIEW")
    fake.addTable("main.sales.csv", Some("CSV"), Some("s3://bucket/written/csv"))
    fake.addTable("main.sales.pq", Some("PARQUET"), Some("s3://bucket/written/pq"))
    val uc = catalogOf(fake)
    try
      def refused(
          name: String,
          opts: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
      ): CloudException = intercept[CloudException](uc.writeDataset(name, events(1), opts))
      refused("main.sales.ext").getMessage shouldContain "don't match the columns"
      refused("main.sales.managed").getMessage shouldContain "catalog-managed commits"
      refused("main.sales.uniform").getMessage shouldContain "UniForm"
      refused("main.sales.v").getMessage shouldContain "views are not written"
      refused("main.sales.csv").getMessage shouldContain "CSV"
      refused("main.sales.pq", iceberg).getMessage shouldContain "PARQUET table"
      Seq("ext", "managed", "uniform", "v", "csv", "pq").foreach { n =>
        refused(s"main.sales.${n}").code shouldMatch {
          case CloudErrorCode.Unsupported | CloudErrorCode.InvalidConfig =>
        }
      }
      val missing = refused("main.sales.none")
      missing.code shouldBe CloudErrorCode.NotFound
      missing.getMessage shouldContain "createTable"
      fake.vendBodies shouldBe Vector.empty
      writes(fake) shouldBe 0
    finally
      uc.close()
  }

  test("drop external tables, and managed tables only with purge") {
    val fake = FakeUnityCatalog()
    fake.addTable("main.sales.ext", Some("PARQUET"), Some("s3://bucket/written/ext"))
    fake.addTable(
      "main.sales.managed",
      Some("ICEBERG"),
      Some("s3://bucket/written/managed"),
      tableType = "MANAGED"
    )
    val uc = catalogOf(fake)
    try
      uc.dropTable("main.sales.ext")
      uc.tableExists("main.sales.ext") shouldBe false

      val e = intercept[CloudException](uc.dropTable("main.sales.managed"))
      e.getMessage shouldContain "purge = true"
      uc.tableExists("main.sales.managed") shouldBe true
      uc.dropTable("main.sales.managed", purge = true)
      fake.deleted shouldBe Vector("main.sales.ext", "main.sales.managed")

      intercept[CloudException](uc.dropTable("main.sales.managed")).code shouldBe
        CloudErrorCode.NotFound
    finally
      uc.close()
  }

end UnityCatalogWriteTest
