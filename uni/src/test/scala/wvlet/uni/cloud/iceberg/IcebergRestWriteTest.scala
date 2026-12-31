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
package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.CloudException
import wvlet.uni.cloud.parquet.ParquetColumn
import wvlet.uni.cloud.parquet.ParquetDatasetWriteOptions
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetType
import wvlet.uni.cloud.parquet.ParquetWriteMode
import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.http.HttpStatus
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.surface.Surface
import wvlet.uni.http.HttpMethod
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

case class RestEvent(id: Long, name: String, country: String) derives Weaver

class IcebergRestWriteTest extends UniTest:

  private val ns     = IcebergNamespace.of("lake")
  private val events = ns.table("events")
  private val append = ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)
  private val schema = ParquetSchema.fromSurface(Surface.of[RestEvent])
  private def rows(ids: Long*): Seq[RestEvent] = ids.map(i => RestEvent(i, s"e${i}", "jp"))

  private def fakeWithNamespace(): FakeRestCatalog =
    val fake = FakeRestCatalog()
    fake.vend = true
    fake.vendExpiresAt = System.currentTimeMillis() + 3600 * 1000L
    fake.namespaces :+= Seq("lake")
    fake

  private def catalogOf(fake: FakeRestCatalog): IcebergRestCatalog = IcebergRestCatalog(
    IcebergRestConfig()
      .withUri(fake.base)
      .withWarehouse("wh")
      .withHttpClient(fake.httpClient)
      .withVendedCredentials
  )

  private def ids(catalog: IcebergRestCatalog, id: IcebergTableId = events): Seq[Long] =
    val ds = catalog.dataset(id)
    try ds.readRows().map(_("id").asInstanceOf[Long]).toSeq.sorted
    finally ds.close()

  private def snapshots(fake: FakeRestCatalog, name: String = "events"): Seq[JSONObject] =
    FakeTableMetadata.objects(fake.tableOf(Seq("lake"), name).get.metadata, "snapshots")

  private def updateTypes(body: JSONObject, key: String, field: String): Seq[String] =
    FakeTableMetadata.objects(body, key).flatMap(FakeTableMetadata.str(_, field))

  test("create and drop namespaces") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(fake)
    try
      catalog.createNamespace(IcebergNamespace.of("new", "nested"), Map("owner" -> "uni"))
      catalog.listNamespaces(IcebergNamespace.of("new")) shouldContain
        IcebergNamespace.of("new", "nested")
      intercept[CloudException] {
        catalog.createNamespace(IcebergNamespace.of("new", "nested"))
      }.statusCode shouldBe Some(409)
      intercept[CloudException] {
        catalog.dropNamespace(IcebergNamespace.of("a"))
      }.getMessage shouldContain "NamespaceNotEmptyException"
      catalog.dropNamespace(IcebergNamespace.of("new", "nested"))
      catalog.listNamespaces(IcebergNamespace.of("new")) shouldBe Seq.empty
    finally
      catalog.close()
  }

  test("create an empty table, append twice, and read it back with vended keys") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    try
      val t = catalog.createTable(events, schema, append.withPartitionBy("country"))
      t.metadataLocation.isDefined shouldBe true
      catalog.tableExists(events) shouldBe true
      ids(catalog) shouldBe Seq.empty
      catalog.writeDataset(events, rows(1, 2), append)
      catalog.writeDataset(events, rows(3), append)
      ids(catalog) shouldBe Seq(1L, 2L, 3L)
      snapshots(fake).size shouldBe 2
      // Each commit asserts the branch it built on and adds one snapshot
      val last = fake.commitBodies.last
      updateTypes(last, "requirements", "type") shouldBe
        Seq("assert-table-uuid", "assert-ref-snapshot-id")
      updateTypes(last, "updates", "action") shouldBe Seq("add-snapshot", "set-snapshot-ref")
      // Data files land under the table location, signed with the vended key, and no hint
      val keys = fake.objects.keys.toSeq
      keys.exists(k => k.startsWith("wh/lake/events/data/") && k.endsWith(".parquet")) shouldBe true
      keys.exists(_.endsWith("version-hint.text")) shouldBe false
      fake.s3Requests.nonEmpty shouldBe true
      fake.s3Requests.forall(_.header("Authorization").exists(_.contains("ASIAVENDED"))) shouldBe
        true
    finally
      catalog.close()
  }

  test("an append keeps the rows of an earlier one when the shared random numbers repeat") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    try
      catalog.createTable(events, schema, append)
      for i <- 1L to 3L do
        scala.util.Random.setSeed(42L)
        catalog.writeDataset(events, rows(i), append)
      ids(catalog) shouldBe Seq(1L, 2L, 3L)
      fake.objects.keys.count(_.endsWith(".parquet")) shouldBe 3
    finally
      catalog.close()
  }

  test("a write to a missing table creates it with its first snapshot in one commit") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    try
      val w = catalog.newDatasetWriter[RestEvent](events, append.withPartitionBy("country"))
      try
        w.writeAll(rows(1, 2, 3))
        // Staged: nobody sees the table before the commit
        catalog.tableExists(events) shouldBe false
      finally
        w.close()
      ids(catalog) shouldBe Seq(1L, 2L, 3L)
      fake.commitCount shouldBe 1
      val body = fake.commitBodies.head
      updateTypes(body, "requirements", "type") shouldBe Seq("assert-create")
      updateTypes(body, "updates", "action") shouldContain "assign-uuid"
      updateTypes(body, "updates", "action") shouldContain "set-location"
      updateTypes(body, "updates", "action") shouldContain "add-snapshot"
      val spec = FakeTableMetadata.objects(
        fake.tableOf(Seq("lake"), "events").get.metadata,
        "partition-specs"
      )
      spec.head.toJSON shouldContain "country"
    finally
      catalog.close()
  }

  test("a create that another writer beats fails and removes its files") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    val other   = catalogOf(fake)
    try
      fake.beforeCommit = List(() => other.writeDataset(events, rows(10), append))
      val e = intercept[ParquetException] {
        catalog.writeDataset(events, rows(1, 2), append)
      }
      e.getMessage shouldContain "created the Iceberg table"
      ids(catalog) shouldBe Seq(10L)
      // Only the other writer's data file remains
      fake.objects.keys.count(_.endsWith(".parquet")) shouldBe 1
    finally
      catalog.close()
      other.close()
  }

  test("an append that loses the race rebases on the other writer's snapshot") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    val other   = catalogOf(fake)
    try
      catalog.writeDataset(events, rows(1), append)
      fake.beforeCommit = List(() => other.writeDataset(events, rows(2), append))
      catalog.writeDataset(events, rows(3), append)
      ids(catalog) shouldBe Seq(1L, 2L, 3L)
      fake.conflictCount shouldBe 1
      snapshots(fake).size shouldBe 3
    finally
      catalog.close()
      other.close()
  }

  test("a write that expects a snapshot conflicts after a 409 instead of replacing new rows") {
    val fake      = fakeWithNamespace()
    val catalog   = catalogOf(fake)
    val other     = catalogOf(fake)
    val overwrite = append.withMode(ParquetWriteMode.Overwrite)
    def read()    =
      val ds = catalog.dataset(events)
      try ds.snapshotId
      finally ds.close()
    try
      catalog.createTable(events, schema, append)
      read() shouldBe None
      fake.beforeCommit = List(() => other.writeDataset(events, rows(1), append))
      intercept[IcebergSnapshotConflict] {
        catalog.writeDataset(events, rows(9), overwrite.withExpectedSnapshot(None))
      }.current shouldBe read()

      val before = read()
      fake.beforeCommit = List(() => other.writeDataset(events, rows(2), append))
      val e = intercept[IcebergSnapshotConflict] {
        catalog.writeDataset(events, rows(9), overwrite.withExpectedSnapshot(before))
      }
      e.expected shouldBe before
      e.current shouldBe read()
      ids(catalog) shouldBe Seq(1L, 2L)
      fake.conflictCount shouldBe 2
      // Only the other writer's data files remain
      fake.objects.keys.count(_.endsWith(".parquet")) shouldBe 2

      catalog.writeDataset(events, rows(9), overwrite.withExpectedSnapshot(read()))
      ids(catalog) shouldBe Seq(9L)
    finally
      catalog.close()
      other.close()
  }

  test("overwrite replaces every row") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    try
      catalog.writeDataset(events, rows(1, 2), append)
      catalog.writeDataset(
        events,
        rows(7),
        ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Overwrite)
      )
      ids(catalog) shouldBe Seq(7L)
    finally
      catalog.close()
  }

  test("delete and update rows merge-on-read, finding rows again after a lost race") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    val other   = catalogOf(fake)
    try
      catalog.writeDataset(events, rows(1, 2, 3, 4), append)
      fake.beforeCommit = List(() => other.writeDataset(events, rows(5, 0), append))
      // The positions are found again on the other writer's snapshot, so its row 5 goes too
      catalog.deleteRows(events, col("id") >= 3L) shouldBe 3L
      fake.conflictCount shouldBe 1
      ids(catalog) shouldBe Seq(0L, 1L, 2L)
      catalog.updateRows(events, col("id") === 2L)(_.updated("name", "two")) shouldBe 1L
      val ds = catalog.dataset(events)
      try
        ds.readRows().map(r => r("id") -> r("name")).toSeq.sortBy(_._1.asInstanceOf[Long]) shouldBe
          Seq(0L -> "e0", 1L -> "e1", 2L -> "two")
      finally ds.close()
    finally
      catalog.close()
      other.close()
  }

  test("row deletes, updates, and schema changes start from the table loaded for the target") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    val other   = catalogOf(fake)
    // Loads of the table by `body`
    def loads(body: => Unit): Int =
      val before = fake.catalogRequests.size
      body
      fake
        .catalogRequests
        .drop(before)
        .count(r => r.method == HttpMethod.GET && r.path.endsWith("/events"))
    def addColumn(name: String) = IcebergTableChange.AddColumn(
      ParquetColumn(name, ParquetType.INT32, Repetition.OPTIONAL)
    )
    try
      catalog.writeDataset(events, rows(1, 2, 3, 4), append)
      // The second load finds the metadata file to read the rows from
      loads(catalog.deleteRows(events, col("id") === 1L) shouldBe 1L) shouldBe 2
      loads(
        catalog.updateRows(events, col("id") === 2L)(_.updated("name", "two")) shouldBe 1L
      ) shouldBe 2
      loads(catalog.alterTable(events, addColumn("a"))) shouldBe 1
      // A lost race loads the table again
      fake.beforeCommit = List(() => other.alterTable(events, addColumn("b")))
      catalog.alterTable(events, addColumn("c"))
      fake.conflictCount shouldBe 1
      val ds = catalog.dataset(events)
      try ds.tableSchema.fields.map(_.name) shouldBe Seq("id", "name", "country", "a", "b", "c")
      finally ds.close()
    finally
      catalog.close()
      other.close()
  }

  test("alter the schema and properties, compact, and expire snapshots") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    try
      catalog.writeDataset(events, rows(1), append)
      catalog.writeDataset(events, rows(2), append)
      catalog.writeDataset(events, rows(3), append)
      catalog.alterTable(
        events,
        IcebergTableChange.AddColumn(ParquetColumn("qty", ParquetType.INT32, Repetition.OPTIONAL)),
        IcebergTableChange.SetProperty("owner", "uni")
      )
      val alter = fake.commitBodies.last
      updateTypes(alter, "requirements", "type") shouldContain "assert-current-schema-id"
      updateTypes(alter, "updates", "action") shouldContain "add-schema"
      updateTypes(alter, "updates", "action") shouldContain "set-properties"
      val ds = catalog.dataset(events)
      try ds.schema.fields.map(_.name) shouldContain "qty"
      finally ds.close()

      catalog
        .compactTable(events, IcebergCompactionOptions.default.withMinInputFiles(2))
        .removedDataFiles shouldBe 3
      ids(catalog) shouldBe Seq(1L, 2L, 3L)

      val metadataFiles = fake.objects.keys.count(_.endsWith(".metadata.json"))
      catalog.expireSnapshots(events, retainLast = 1) shouldBe 3
      snapshots(fake).size shouldBe 1
      updateTypes(fake.commitBodies.last, "updates", "action") shouldBe Seq("remove-snapshots")
      // The catalog's metadata files stay; the expired data files are gone
      fake.objects.keys.count(_.endsWith(".metadata.json")) shouldBe metadataFiles + 1
      fake.objects.keys.count(_.endsWith(".parquet")) shouldBe 1
      ids(catalog) shouldBe Seq(1L, 2L, 3L)
    finally
      catalog.close()
    end try
  }

  test("a commit whose state is unknown counts when it landed and keeps its files when not") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    try
      catalog.writeDataset(events, rows(1), append)
      fake.commitFailures = List(HttpStatus.GatewayTimeout_504 -> true)
      catalog.writeDataset(events, rows(2), append)
      ids(catalog) shouldBe Seq(1L, 2L)

      fake.commitFailures = List(HttpStatus.BadGateway_502 -> false)
      val files = fake.objects.keys.count(_.endsWith(".parquet"))
      val e     = intercept[ParquetException] {
        catalog.writeDataset(events, rows(3), append)
      }
      e.getMessage shouldContain "may or may not have landed"
      fake.objects.keys.count(_.endsWith(".parquet")) shouldBe files + 1
      ids(catalog) shouldBe Seq(1L, 2L)

      // A delete keeps its files too when the reload that checks the table fails as well
      fake.commitFailures = List(HttpStatus.GatewayTimeout_504 -> false)
      fake.failLoadsAfterCommit = 1
      val before = fake.objects.keySet.toSet
      intercept[IcebergCatalogTable.CommitStateUnknown] {
        catalog.deleteRows(events, col("id") === 1L)
      }
      (fake.objects.keySet.toSet -- before).nonEmpty shouldBe true
      before.subsetOf(fake.objects.keySet) shouldBe true
      fake.failLoadsAfterCommit = 0
      ids(catalog) shouldBe Seq(1L, 2L)
    finally
      catalog.close()
  }

  test("drop, register, and rename tables") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    try
      catalog.writeDataset(events, rows(1, 2), append)
      val location = catalog.loadTable(events).metadataLocation.get
      catalog.dropTable(events)
      catalog.tableExists(events) shouldBe false
      fake.purged shouldBe Seq.empty

      val restored = ns.table("restored")
      catalog.registerTable(restored, location).metadataLocation shouldBe Some(location)
      ids(catalog, restored) shouldBe Seq(1L, 2L)

      val renamed = ns.table("renamed")
      catalog.renameTable(restored, renamed)
      catalog.tableExists(restored) shouldBe false
      ids(catalog, renamed) shouldBe Seq(1L, 2L)
      catalog.writeDataset(renamed, rows(3), append)
      ids(catalog, renamed) shouldBe Seq(1L, 2L, 3L)

      catalog.dropTable(renamed, purge = true)
      fake.purged.size shouldBe 1
      intercept[CloudException] {
        catalog.dropTable(renamed)
      }.statusCode shouldBe Some(404)
    finally
      catalog.close()
  }

  test("a table that writes files outside its location is refused before writing") {
    val fake    = fakeWithNamespace()
    val catalog = catalogOf(fake)
    try
      catalog.createTable(
        events,
        schema,
        append.withTableProperties(Map("write.data.path" -> "s3://elsewhere/data"))
      )
      val e = intercept[ParquetException] {
        catalog.writeDataset(events, rows(1), append)
      }
      e.getMessage shouldContain "write.data.path"
      fake.objects.keys.count(_.endsWith(".parquet")) shouldBe 0
    finally
      catalog.close()
  }

  test("the commit diff asserts what each change builds on") {
    def obj(s: String): JSONObject = JSON.parse(s).asInstanceOf[JSONObject]
    val base                       = obj(
      """{"format-version": 2, "table-uuid": "u1", "location": "s3://b/t", "last-column-id": 2,
        | "current-schema-id": 0, "schemas": [{"schema-id": 0, "type": "struct", "fields": []}],
        | "default-spec-id": 0, "partition-specs": [{"spec-id": 0, "fields": []}],
        | "last-partition-id": 999, "default-sort-order-id": 0,
        | "sort-orders": [{"order-id": 0, "fields": []}], "properties": {"a": "1", "b": "2"},
        | "current-snapshot-id": 5, "snapshots": [{"snapshot-id": 5}],
        | "last-updated-ms": 1}""".stripMargin
    )
    val next = FakeTableMetadata.set(
      base,
      "schemas" ->
        JSONArray(
          FakeTableMetadata.objects(base, "schemas") :+
            obj("""{"schema-id": 1, "type": "struct", "fields": []}""")
        ),
      "current-schema-id" -> JSONLong(1),
      "properties"        -> obj("""{"a": "1", "c": "3"}"""),
      "last-updated-ms"   -> JSONLong(2)
    )
    val change = IcebergRestCommit.diff(base, next)
    change.requirements.flatMap(FakeTableMetadata.str(_, "type")) shouldBe
      Seq("assert-table-uuid", "assert-last-assigned-field-id", "assert-current-schema-id")
    change.updates.flatMap(FakeTableMetadata.str(_, "action")) shouldBe
      Seq("add-schema", "set-current-schema", "set-properties", "remove-properties")
    // The new schema is set as the one just added
    change.updates(1).toJSON shouldContain "-1"

    val unknown = FakeTableMetadata.set(base, "encryption-keys" -> JSONArray(IndexedSeq(obj("{}"))))
    intercept[ParquetException] {
      IcebergRestCommit.diff(base, unknown)
    }.getMessage shouldContain "encryption-keys"
  }

end IcebergRestWriteTest
