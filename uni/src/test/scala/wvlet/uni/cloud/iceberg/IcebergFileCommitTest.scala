package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.storage.ObjectUri
import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.parquet.ColumnVector.BinaryColumn
import wvlet.uni.cloud.parquet.ColumnVector.LongColumn
import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.http.HttpStatus
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest

/** Commits files that writers other than the dataset writers made */
class IcebergFileCommitTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def newRoot(): String =
    val root = FileSystem.createTempDirectory("uni-iceberg-commit")
    dirs = root :: dirs
    root.resolve("sales").path

  private val schema = ParquetSchema
    .builder()
    .optional("id", ParquetType.INT64)
    .optional("item", ParquetType.STRING)
    .build()

  private val create    = ParquetDatasetWriteOptions.default
  private val append    = create.withMode(ParquetWriteMode.Append)
  private val overwrite = create.withMode(ParquetWriteMode.Overwrite)

  // Rows (i, "item-i"), whose item is null for multiples of 3
  private def batch(s: ParquetSchema, ids: Seq[Long]): ColumnBatch =
    val items   = ids.map(i => s"item-${i}".getBytes("UTF-8"))
    val offsets = items.scanLeft(0)(_ + _.length).toArray
    ColumnBatch(
      ids.size,
      IndexedSeq(
        LongColumn(s.field("id").get, ids.toArray, null),
        BinaryColumn(
          s.field("item").get,
          offsets,
          items.flatten.toArray,
          ids.map(_ % 3 == 0).toArray
        )
      )
    )

  private def bytesOf(
      s: ParquetSchema,
      path: String,
      ids: Seq[Long]
  ): (Array[Byte], IcebergDataFile) =
    val out = java.io.ByteArrayOutputStream()
    val w   = Parquet.newBatchWriter(out, s)
    w.write(batch(s, ids))
    w.close()
    (out.toByteArray, IcebergDataFile.of(path, w))

  /** Writes a file as another process would, knowing only the root and the schema */
  private def write(c: IcebergFileCommit, name: String, ids: Long*): IcebergDataFile =
    val (bytes, f) = bytesOf(c.schema, s"data/${name}.parquet", ids)
    val p          = IOPath.parse(s"${c.root}${f.path}")
    FileSystem.createDirectoryIfNotExists(p.parent.get)
    FileSystem.writeBytes(p, bytes)
    f

  private def using[A](c: IcebergFileCommit)(f: IcebergFileCommit => A): A =
    try f(c)
    finally c.close()

  private def commit(root: String, options: ParquetDatasetWriteOptions)(
      files: (String, Seq[Long])*
  ): Option[Long] =
    using(Iceberg.newFileCommit(root, schema, options))(c =>
      c.commit(files.map((n, ids) => write(c, n, ids*)))
    )

  private def ids(root: String): Seq[Long] =
    val ds = Parquet.dataset(root)
    try ds.readRows().map(_("id").asInstanceOf[Long]).toSeq.sorted
    finally ds.close()

  private def exists(root: String, name: String): Boolean = FileSystem.exists(
    IOPath.parse(s"${root}/data/${name}.parquet")
  )

  test("create a table from several files, append to it, and replace its rows") {
    val root = newRoot()
    commit(root, create)("a" -> Seq(1, 2), "b" -> Seq(3)).isDefined shouldBe true
    ids(root) shouldBe Seq(1L, 2L, 3L)
    commit(root, append)("c" -> Seq(4)).isDefined shouldBe true
    ids(root) shouldBe Seq(1L, 2L, 3L, 4L)
    commit(root, overwrite)("d" -> Seq(9)).isDefined shouldBe true
    ids(root) shouldBe Seq(9L)
    // An overwrite with no files removes every row, and an append with none commits nothing
    commit(root, overwrite)().isDefined shouldBe true
    ids(root) shouldBe Seq.empty
    commit(root, append)() shouldBe None
    intercept[ParquetException](commit(root, create)("e" -> Seq(1))).getMessage shouldContain
      "already an Iceberg table"
  }

  test("record the column metrics that a dataset writer records") {
    val (a, b) = (newRoot(), newRoot())
    val rows   = Seq(1L, 2L, 3L, 4L)
    commit(a, create)("a" -> rows)
    val w      = Parquet.newDatasetBatchWriter(
      b,
      schema,
      create.withTableFormat(ParquetTableFormat.Iceberg)
    )
    w.write(batch(schema, rows))
    w.close()
    def record(root: String): Map[String, Any] =
      val dir      = IOPath.parse(s"${root}/metadata")
      val manifest = FileSystem.list(dir).find(_.fileName.endsWith("-m0.avro")).get
      val d        =
        Avro
          .read(FileSystem.readBytes(manifest), manifest.path)
          .records
          .map(_.asInstanceOf[Map[String, Any]])
          .head("data_file")
          .asInstanceOf[Map[String, Any]] - "file_path"
      def plain(v: Any): Any =
        v match
          case b: Array[Byte] =>
            b.toSeq
          case m: Map[?, ?] =>
            m.map((k, x) => k -> plain(x))
          case s: Seq[?] =>
            s.map(plain)
          case x =>
            x
      d.map((k, v) => k -> plain(v))
    val r = record(a)
    r shouldBe record(b)
    r("null_value_counts").toString shouldContain "1"
  }

  test("an append rebases on another writer's snapshot") {
    val root = newRoot()
    commit(root, create)("a" -> Seq(1))
    using(Iceberg.newFileCommit(root, schema, append)) { c =>
      val f = write(c, "b", 2)
      commit(root, append)("other" -> Seq(3))
      c.commit(Seq(f)).isDefined shouldBe true
    }
    ids(root) shouldBe Seq(1L, 2L, 3L)
  }

  test("fail when the table has another snapshot than expected, and keep the files") {
    val root = newRoot()
    val read = commit(root, create)("a" -> Seq(1))
    using(Iceberg.newFileCommit(root, schema, overwrite.withExpectedSnapshot(read))) { c =>
      val f     = write(c, "b", 2)
      val other = commit(root, append)("other" -> Seq(3))
      // Trying again finds the same conflict
      (1 to 2).foreach { _ =>
        intercept[IcebergSnapshotConflict](c.commit(Seq(f))).current shouldBe other
      }
      c.landed() shouldBe None
    }
    ids(root) shouldBe Seq(1L, 3L)
    exists(root, "b") shouldBe true
  }

  test("fail when another writer changes the schema or creates the table, and keep the files") {
    val root = newRoot()
    using(Iceberg.newFileCommit(root, schema, create)) { c =>
      commit(root, create)("other" -> Seq(2))
      val f = write(c, "a", 1)
      intercept[ParquetException](c.commit(Seq(f))).getMessage shouldContain
        "created the Iceberg table"
      c.landed() shouldBe None
    }
    using(Iceberg.newFileCommit(root, schema, append)) { c =>
      val f = write(c, "b", 1)
      Iceberg.alterTable(root, IcebergTableChange.RenameColumn("item", "product"))
      intercept[ParquetException](c.commit(Seq(f))).getMessage shouldContain "changed the schema"
    }
    ids(root) shouldBe Seq(2L)
    exists(root, "a") shouldBe true
    exists(root, "b") shouldBe true
  }

  test("commit the same files again after a commit that failed before it was sent") {
    val root = newRoot()
    using(Iceberg.newFileCommit(root, schema, create)) { c =>
      val f = write(c, "a", 1)
      // A file in place of the metadata folder fails the manifest's write
      val metadata = IOPath.parse(s"${root}/metadata")
      FileSystem.writeString(metadata, "")
      intercept[ParquetException](c.commit(Seq(f)))
      c.landed() shouldBe None
      FileSystem.delete(metadata)
      c.commit(Seq(f)).isDefined shouldBe true
    }
    ids(root) shouldBe Seq(1L)
  }

  test("write with the field IDs of the table") {
    val root = newRoot()
    commit(root, create)("a" -> Seq(1))
    Iceberg.alterTable(
      root,
      IcebergTableChange.DropColumn("id"),
      IcebergTableChange.AddColumn(ParquetColumn("id", ParquetType.INT64, Repetition.OPTIONAL))
    )
    using(Iceberg.newFileCommit(root, schema, append)) { c =>
      c.schema.field("id").get.fieldId shouldBe Some(3)
      c.commit(Seq(write(c, "b", 7)))
    }
    val ds = Parquet.dataset(root)
    try ds.readRows().map(_.getOrElse("id", null)).toSet shouldBe Set(null, 7L)
    finally ds.close()
  }

  test("refuse partitioned tables, files of another schema, and paths outside the table") {
    val root = newRoot()
    intercept[ParquetException](Iceberg.newFileCommit(root, schema, create.withPartitionBy("item")))
      .getMessage shouldContain "partitioned"
    // A file without field IDs
    intercept[ParquetException](bytesOf(schema, "data/x.parquet", Seq(1))).getMessage shouldContain
      "has no field ID"
    using(Iceberg.newFileCommit(root, schema, create)) { c =>
      val f = write(c, "a", 1)
      intercept[ParquetException](c.commit(Seq(f.copy(columns = f.columns.take(1)))))
        .getMessage shouldContain "wasn't written with the schema"
      Seq("a.parquet", "/data/a.parquet", "data/../../a.parquet", "metadata/a.parquet", "data//a")
        .foreach(p => intercept[IllegalArgumentException](c.commit(Seq(f.copy(path = p)))))
      intercept[IllegalArgumentException](c.commit(Seq(f, f))).getMessage shouldContain "twice"
      val id = c.commit(Seq(f))
      id.isDefined shouldBe true
      // A second call finds the first one's snapshot
      c.commit(Seq(f)) shouldBe id
    }
    ids(root) shouldBe Seq(1L)
  }

  // ---- Commits that several processes send ----

  private val key = "test.write-id"

  private def summaries(root: String): Seq[String] =
    val dir = IOPath.parse(s"${root}/metadata")
    FileSystem
      .list(dir)
      .filter(_.fileName.endsWith(".metadata.json"))
      .map(p => FileSystem.readString(p))
      .sortBy(_.length)
      .lastOption
      .toSeq

  private def manifests(root: String): Seq[String] = FileSystem
    .list(IOPath.parse(s"${root}/metadata"))
    .map(_.fileName)
    .filter(_.endsWith(".avro"))

  test("take a commit once when two processes send it, whoever is first") {
    Seq(append, overwrite).foreach { options =>
      val root = newRoot()
      commit(root, create)("a" -> Seq(1))
      using(Iceberg.newFileCommit(root, schema, options)) { c1 =>
        using(Iceberg.newFileCommit(root, schema, options)) { c2 =>
          val id = c1.newCommitId(key, "w1")
          c2.newCommitId(key, "w1") shouldBe id
          val f = write(c1, "b", 2)
          Iceberg.findCommit(root, id) shouldBe None
          val landed = c1.commit(Seq(f), id)
          val before = manifests(root).size
          // Loses the race, and finds the commit in the table that it would rebase on
          c2.commit(Seq(f), id) shouldBe landed
          c2.landed() shouldBe landed
          manifests(root).size shouldBe before
          Iceberg.findCommit(root, id) shouldBe landed
          // Also from a commit that opens on the table with it, and after others
          commit(root, append)("other" -> Seq(9))
          using(Iceberg.newFileCommit(root, schema, options))(_.commit(Seq(f), id)) shouldBe landed
        }
      }
      summaries(root).head shouldContain key
      ids(root).count(_ == 2L) shouldBe 1
      ids(root).count(_ == 9L) shouldBe 1
    }
  }

  test("take a commit that creates the table once, and tell it from another writer's table") {
    val root = newRoot()
    using(Iceberg.newFileCommit(root, schema, create)) { c1 =>
      using(Iceberg.newFileCommit(root, schema, create)) { c2 =>
        val id = c1.newCommitId(key, "w1")
        id shouldBe IcebergCommitId(key, "w1")
        Iceberg.findCommit(root, id) shouldBe None
        val f      = write(c1, "a", 1)
        val landed = c1.commit(Seq(f), id)
        c2.commit(Seq(f), id) shouldBe landed
      }
    }
    ids(root) shouldBe Seq(1L)

    val other = newRoot()
    using(Iceberg.newFileCommit(other, schema, create)) { c =>
      commit(other, create)("other" -> Seq(2))
      val f = write(c, "a", 1)
      intercept[ParquetException](c.commit(Seq(f), IcebergCommitId(key, "w1")))
        .getMessage shouldContain "created the Iceberg table"
    }
    ids(other) shouldBe Seq(2L)
  }

  test("refuse a commit when it may have been in an expired snapshot") {
    val root = newRoot()
    commit(root, create)("a" -> Seq(1))
    val open = Iceberg.newFileCommit(root, schema, append)
    using(open) { paused =>
      val id = paused.newCommitId(key, "w1")
      val f  = write(paused, "b", 2)
      using(Iceberg.newFileCommit(root, schema, append))(_.commit(Seq(f), id)).isDefined shouldBe
        true
      // Expiry that leaves the commit's snapshot changes nothing
      Iceberg.expireSnapshots(root, retainLast = 1)
      Iceberg.findCommit(root, id).isDefined shouldBe true
      commit(root, append)("c" -> Seq(3))
      Iceberg.expireSnapshots(root, retainLast = 1)
      intercept[IcebergCommitUncertain](Iceberg.findCommit(root, id)).getMessage shouldContain
        "expired"
      // Neither a process that was paused nor a new one adds the rows again
      (1 to 2).foreach(_ => intercept[IcebergCommitUncertain](paused.commit(Seq(f), id)))
      // Not known, rather than not landed: the caller would delete the files of the table
      intercept[IcebergCommitUncertain](paused.landed())
      using(Iceberg.newFileCommit(root, schema, append)) { c =>
        intercept[IcebergCommitUncertain](c.commit(Seq(f), id))
      }
      // Expired snapshots from before a write don't matter to it
      using(Iceberg.newFileCommit(root, schema, append)) { c =>
        c.commit(Seq(write(c, "d", 4)), c.newCommitId(key, "w2")).isDefined shouldBe true
      }
    }
    ids(root) shouldBe Seq(1L, 2L, 3L, 4L)
  }

  test("refuse a commit to a table that was dropped and made again") {
    val root = newRoot()
    commit(root, create)("a" -> Seq(1))
    using(Iceberg.newFileCommit(root, schema, append)) { c =>
      val id = c.newCommitId(key, "w1")
      Iceberg.dropTable(root)
      commit(root, create)("other"  -> Seq(2))
      commit(root, append)("other2" -> Seq(3))
      val f = write(c, "b", 1)
      intercept[ParquetException](c.commit(Seq(f), id)).getMessage shouldContain "made again"
      c.landed() shouldBe None
      using(Iceberg.newFileCommit(root, schema, append))(c2 =>
        intercept[ParquetException](c2.commit(Seq(f), id)).getMessage shouldContain "made again"
      )
    }
    ids(root) shouldBe Seq(2L, 3L)
  }

  private val bucket = "s3://bucket/t"

  private class FlakyStore extends SyncMemoryStore:
    var failPut                    = false
    var failDelete                 = false
    var beforeVersion2: () => Unit = () => ()

    private def fail(): Nothing = throw java.io.IOException("access denied")

    override def put(uri: ObjectUri, content: Array[Byte], contentType: String): Unit =
      if failPut then
        fail()
      super.put(uri, content, contentType)

    override def putIfAbsent(
        uri: ObjectUri,
        content: Array[Byte],
        contentType: String
    ): Option[String] =
      if uri.toString.endsWith("/v2.metadata.json") then
        val hook = beforeVersion2
        beforeVersion2 = () => ()
        hook()
      super.putIfAbsent(uri, content, contentType)

    override def delete(uri: ObjectUri): Unit =
      if failDelete then
        fail()
      super.delete(uri)

  private def putIn(store: FlakyStore, c: IcebergFileCommit, name: String, ids: Long*) =
    val (bytes, f) = bytesOf(c.schema, s"data/${name}.parquet", ids)
    store.putObject(s"${bucket}/${f.path}", bytes)
    f

  private def addTo(store: FlakyStore, name: String, options: ParquetDatasetWriteOptions)(
      ids: Long*
  ): Unit =
    using(Iceberg.newFileCommit(store, bucket, schema, options))(c =>
      c.commit(Seq(putIn(store, c, name, ids*)))
    )

  test("find the commit of another process when this one's requests fail") {
    val store = FlakyStore()
    addTo(store, "a", create)(1)
    def open() = Iceberg.newFileCommit(store, bucket, schema, append)
    using(open()) { late =>
      using(open()) { failing =>
        using(open()) { first =>
          val id     = first.newCommitId(key, "w1")
          val f      = putIn(store, first, "b", 2)
          val landed = first.commit(Seq(f), id)
          store.failPut = true
          failing.commit(Seq(f), id) shouldBe landed
          store.failPut = false
          store.failDelete = true
          late.commit(Seq(f), id) shouldBe landed
          store.failDelete = false
          // One that isn't there
          store.failPut = true
          intercept[Exception](open().commit(Seq(f), IcebergCommitId(key, "w2")))
          Iceberg.findCommit(store, bucket, id) shouldBe landed
        }
      }
    }
  }

  test("not take the create of a deleted version for the commit of another process") {
    val store = FlakyStore()
    addTo(store, "a", create)(1)
    using(Iceberg.newFileCommit(store, bucket, schema, append)) { paused =>
      val id     = paused.newCommitId(key, "w1")
      val f      = putIn(store, paused, "b", 2)
      var landed = Option.empty[Long]
      store.beforeVersion2 =
        () =>
          addTo(store, "c", append)(3)
          // An expiry deletes the versions that are older than the kept snapshot's millisecond
          val now = System.currentTimeMillis()
          while System.currentTimeMillis() < now + 3 do
            (
          )
          landed = using(Iceberg.newFileCommit(store, bucket, schema, append))(_.commit(Seq(f), id))
          Iceberg.expireSnapshots(store, bucket, retainLast = 1)
          store.keys(s"${bucket}/metadata/v2.metadata.json") shouldBe Nil
      paused.commit(Seq(f), id) shouldBe landed
      landed.isDefined shouldBe true
      // Readers that trust the hint would see the deleted version
      val hint = String(store.getObject(s"${bucket}/metadata/version-hint.text").get, "UTF-8")
      hint.trim shouldBe "4"
    }
  }

  test("refuse a commit ID whose key is one of Iceberg's summary fields") {
    Seq("operation", "total-records", "").foreach(k =>
      intercept[IllegalArgumentException](IcebergCommitId(k, "w1"))
    )
    intercept[IllegalArgumentException](IcebergCommitId(key, ""))
  }

  // ---- REST catalogs ----

  private val events = IcebergNamespace.of("lake").table("events")

  private def withCatalog(f: (FakeRestCatalog, IcebergRestCatalog) => Unit): Unit =
    val fake = FakeRestCatalog()
    fake.vend = true
    fake.vendExpiresAt = System.currentTimeMillis() + 3600 * 1000L
    fake.namespaces :+= Seq("lake")
    val catalog = IcebergRestCatalog(
      IcebergRestConfig()
        .withUri(fake.base)
        .withWarehouse("wh")
        .withHttpClient(fake.httpClient)
        .withVendedCredentials
    )
    try f(fake, catalog)
    finally catalog.close()

  private def put(fake: FakeRestCatalog, c: IcebergFileCommit, name: String, ids: Long*) =
    val (bytes, f) = bytesOf(c.schema, s"data/${name}.parquet", ids)
    fake.objects(s"${c.root.stripPrefix("s3://bucket/")}${f.path}") = bytes
    f

  private def rows(catalog: IcebergRestCatalog): Seq[Long] =
    val ds = catalog.dataset(events)
    try ds.readRows().map(_("id").asInstanceOf[Long]).toSeq.sorted
    finally ds.close()

  test("commit files through a REST catalog, which creates the table with them") {
    withCatalog { (fake, catalog) =>
      using(catalog.newFileCommit(events, schema)) { c =>
        val fs = Seq(put(fake, c, "a", 1, 2), put(fake, c, "b", 3))
        catalog.tableExists(events) shouldBe false
        c.commit(fs).isDefined shouldBe true
      }
      rows(catalog) shouldBe Seq(1L, 2L, 3L)
      fake.commitCount shouldBe 1
    }
  }

  test("take a commit once through a REST catalog, also one that drops summary properties") {
    Seq(false, true).foreach { drops =>
      withCatalog { (fake, catalog) =>
        fake.dropsSummaryProperties = drops
        val created = IcebergCommitId(key, "w0")
        catalog.findCommit(events, created) shouldBe None
        using(catalog.newFileCommit(events, schema)) { c1 =>
          using(catalog.newFileCommit(events, schema)) { c2 =>
            val f      = put(fake, c1, "a", 1)
            val landed = c1.commit(Seq(f), created)
            c2.commit(Seq(f), created) shouldBe landed
          }
        }
        using(catalog.newFileCommit(events, schema, append)) { c1 =>
          using(catalog.newFileCommit(events, schema, append)) { c2 =>
            val id = c1.newCommitId(key, "w1")
            id.tableUuid.isDefined shouldBe true
            val f = put(fake, c1, "b", 2)
            // The answer is lost, and another process sends the commit again
            fake.commitFailures = List(HttpStatus.GatewayTimeout_504 -> true)
            fake.failLoadsAfterCommit = 1
            intercept[IcebergCommitUncertain](c1.commit(Seq(f), id))
            fake.failLoadsAfterCommit = 0
            c2.commit(Seq(f), id).isDefined shouldBe true
            c1.landed() shouldBe c2.landed()
            catalog.findCommit(events, id) shouldBe c2.landed()
          }
        }
        rows(catalog) shouldBe Seq(1L, 2L)
      }
    }
  }

  test("tell a commit that landed without an answer from one that may still land") {
    withCatalog { (fake, catalog) =>
      using(catalog.newFileCommit(events, schema))(c => c.commit(Seq(put(fake, c, "a", 1))))
      // Landed, and the table shows it
      fake.commitFailures = List(HttpStatus.GatewayTimeout_504 -> true)
      using(catalog.newFileCommit(events, schema, append))(c =>
        c.commit(Seq(put(fake, c, "b", 2))).isDefined shouldBe true
      )
      rows(catalog) shouldBe Seq(1L, 2L)
      // Landed, but the table can't be loaded until later
      fake.commitFailures = List(HttpStatus.GatewayTimeout_504 -> true)
      fake.failLoadsAfterCommit = 2
      using(catalog.newFileCommit(events, schema, append)) { c =>
        val f = put(fake, c, "c", 3)
        intercept[IcebergCommitUncertain](c.commit(Seq(f)))
        // The catalog still doesn't answer
        intercept[IcebergCommitUncertain](c.landed())
        c.landed().isDefined shouldBe true
        c.commit(Seq(f)) shouldBe c.landed()
      }
      fake.failLoadsAfterCommit = 0
      rows(catalog) shouldBe Seq(1L, 2L, 3L)
      // Not landed, though the catalog may still apply it
      fake.commitFailures = List(HttpStatus.BadGateway_502 -> false)
      using(catalog.newFileCommit(events, schema, append)) { c =>
        val before = fake.objects.keySet.toSet
        intercept[IcebergCommitUncertain](c.commit(Seq(put(fake, c, "d", 4))))
        intercept[IcebergCommitUncertain](c.landed())
        before.subsetOf(fake.objects.keySet) shouldBe true
      }
      rows(catalog) shouldBe Seq(1L, 2L, 3L)
    }
  }

end IcebergFileCommitTest
