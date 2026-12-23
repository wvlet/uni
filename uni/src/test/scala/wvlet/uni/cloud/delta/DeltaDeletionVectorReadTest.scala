package wvlet.uni.cloud.delta

import wvlet.uni.cloud.iceberg.IcebergDeletes
import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets

case class DvPoint(id: Long, name: String) derives Weaver

/**
  * Reads Delta tables whose files have deletion vectors. `dv` under
  * `src/test/resources/parquet/delta` and Spark's rows of each version (`dv_expected.jsonl`) were
  * written by delta-spark (`make_delta_dv.py` there); other cases write their vectors by hand.
  */
class DeltaDeletionVectorReadTest extends UniTest:
  FileSystemInit.init()

  private val fixture: IOPath = TestFiles.path("delta/dv")

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  private def options(version: Long): ParquetDatasetOptions = ParquetDatasetOptions
    .default
    .withVersion(version)

  /** Spark's rows by version, as (id, name, country) */
  private lazy val expected: Seq[(Long, Seq[(Any, Any, Any)])] = FileSystem
    .readString(TestFiles.path("delta/dv_expected.jsonl"))
    .split('\n')
    .toSeq
    .filter(_.nonEmpty)
    .map { line =>
      val o = JSON.parse(line).asInstanceOf[JSONObject]
      (o.get("version"), o.get("rows")) match
        case (Some(JSONLong(v)), Some(JSONArray(rows))) =>
          v ->
            rows.map { case r: JSONObject =>
              def value(k: String): Any =
                r.get(k) match
                  case Some(JSONLong(n)) =>
                    n
                  case Some(JSONString(s)) =>
                    s
                  case _ =>
                    null
              (value("id"), value("name"), value("country"))
            }
        case _ =>
          fail(s"unexpected line: ${line}")
    }

  private def tuples(rows: Iterable[Map[String, Any]]): Seq[(Any, Any, Any)] = rows
    .toSeq
    .map(r => (r("id"), r("name"), r("country")))
    .sortBy(_._1.asInstanceOf[Long])

  test("read the rows Spark reads, at every version") {
    expected.map(_._1) shouldBe (0L to 5L)
    expected.foreach { (v, rows) =>
      val ds = Parquet.dataset(fixture.path, options(v))
      try tuples(ds.readRows().toSeq) shouldBe rows
      finally ds.close()
    }
  }

  test("apply deletion vectors before filters, and for any selected columns") {
    val live = expected.last._2
    val ds   = Parquet.dataset(fixture.path)
    try
      val us = ParquetReadOptions.default.withFilter(col("country") === "US" && col("id") < 10L)
      tuples(ds.readRows(us).toSeq) shouldBe
        live.filter((id, _, c) => c == "US" && id.asInstanceOf[Long] < 10)
      // A deleted row doesn't match
      ds.readRows(ParquetReadOptions.default.withFilter(col("id") === 7L)).toSeq shouldBe Seq.empty
      // No file column, one file column, and small batches
      ds.readRows(ParquetReadOptions.default.withColumns("country"))
        .map(_("country"))
        .toSeq
        .sorted(using Ordering.by(_.toString)) shouldBe
        live.map(_._3).sorted(using Ordering.by(_.toString))
      ds.readRows(ParquetReadOptions.default.withColumns("name").withBatchSize(3)).size shouldBe
        live.size
      ds.readBatches().map(_.numRows).sum shouldBe live.size
    finally
      ds.close()
  }

  test("the raw files keep the deleted rows") {
    val ds = Parquet.dataset(
      fixture.path,
      // The deletion vector files are in the table's folder too
      ParquetDatasetOptions
        .default
        .withTableFormat(ParquetTableFormat.Files)
        .withFileExtension(".parquet")
    )
    // The 40 rows inserted, and the updated one
    try ds.readRows().size shouldBe 41
    finally ds.close()
  }

  private def fixtureStore(root: String): MemoryObjectStore =
    val store = MemoryObjectStore()
    ParquetDataset
      .listLocal(fixture)
      .foreach { l =>
        store.putObject(
          s"${root}/${l.segments.mkString("/")}",
          FileSystem.readBytes(IOPath.parse(l.path))
        )
      }
    store

  test("read asynchronously from an object store") {
    val store = fixtureStore("s3://lake/dv")
    // Version 2: two vectors in one file
    val v2 = Parquet.datasetAsync(store, "s3://lake/dv", options(2)).flatMap(_.readAllRowsAsync())
    val v5 = Parquet.datasetAsync(store, "s3://lake/dv").flatMap(_.readAllRowsAsync())
    v2.flatMap(a => v5.map(b => (a, b)))
      .map { (a, b) =>
        tuples(a) shouldBe expected(2)._2
        tuples(b) shouldBe expected(5)._2
      }
  }

  test("a missing deletion vector file fails the open and names the file") {
    val store = fixtureStore("s3://lake/dv")
    val files = store.keys("s3://lake/dv/").filter(_.contains("deletion_vector_"))
    (files.size > 0) shouldBe true
    val partial = MemoryObjectStore()
    store
      .keys("s3://lake/dv/")
      .filterNot(files.contains)
      .foreach(k => partial.putObject(k, store.getObject(k).get))
    Parquet
      .datasetAsync(partial, "s3://lake/dv")
      .map(_ => "opened")
      .recover { case e: ParquetException =>
        e.getMessage
      }
      .map { msg =>
        msg shouldContain "Failed to read s3://lake/dv/deletion_vector_"
      }
  }

  // ---- Hand-written vectors ----

  private val root = "s3://lake/t"

  private val prologue: Seq[String] =
    val schema =
      """{"type":"struct","fields":[{"name":"id","type":"long","nullable":false,"metadata":{}},{"name":"name","type":"string","nullable":false,"metadata":{}}]}"""
    Seq(
      """{"protocol":{"minReaderVersion":3,"minWriterVersion":7,"readerFeatures":["deletionVectors"],"writerFeatures":["deletionVectors"]}}""",
      s"""{"metaData":{"id":"t","format":{"provider":"parquet","options":{}},"schemaString":${JSONString(
          schema
        ).toJSON},"partitionColumns":[],"configuration":{}}}"""
    )

  private val data: Array[Byte] = Parquet.writeBytes((0L until 10L).map(i => DvPoint(i, s"n${i}")))

  private def add(dv: Option[JSONObject], path: String = "a.parquet", rows: Long = 10): String =
    val d = dv.map(x => s""","deletionVector":${x.toJSON}""").getOrElse("")
    s"""{"add":{"path":"${path}","partitionValues":{},"size":${data
        .length},"modificationTime":0,"dataChange":true,"stats":"{\\"numRecords\\":${rows}}"${d}}}"""

  /** The ids a table of these `add` lines reads, or its error message */
  private def read(adds: Seq[String], files: (String, Array[Byte])*): Rx[Any] =
    val store = MemoryObjectStore()
    store.putObject(s"${root}/a.parquet", data)
    files.foreach((p, b) => store.putObject(p, b))
    store.putObject(
      s"${root}/_delta_log/${DeltaWrite.commitName(0)}",
      utf8((prologue ++ adds).mkString("\n"))
    )
    Parquet
      .datasetAsync(store, root)
      .flatMap(_.readAllAsync[DvPoint]())
      .map(_.map(_.id): Any)
      .recover { case e: ParquetException =>
        e.getMessage
      }

  private def bitmap(positions: Long*): Array[Byte] =
    val blob = IcebergDeletes.deletionVectorBlob(positions.toArray)
    blob.slice(4, blob.length - 4)

  private def descriptor(
      storageType: String,
      pathOrInlineDv: String,
      size: Long,
      cardinality: Long,
      offset: Option[Long] = None
  ): JSONObject = JSONObject(
    Seq("storageType" -> JSONString(storageType), "pathOrInlineDv" -> JSONString(pathOrInlineDv)) ++
      offset.map(o => "offset" -> JSONLong(o)) ++
      Seq("sizeInBytes" -> JSONLong(size), "cardinality" -> JSONLong(cardinality))
  )

  private def inlineDv(bytes: Array[Byte], cardinality: Long): JSONObject = descriptor(
    "i",
    DeltaDeletionVector.Z85.encode(bytes),
    bytes.length,
    cardinality
  )

  private def rejects(message: String, adds: Seq[String], files: (String, Array[Byte])*): Rx[Any] =
    read(adds, files*).map { result =>
      result.toString shouldContain message
    }

  private def all(checks: Rx[Any]*): Rx[Any] = checks.reduce((a, b) => a.flatMap(_ => b))

  test("read inline vectors, with and without Z85 padding") {
    all(
      read(Seq(add(Some(inlineDv(bitmap(0, 9), 2))))).map(_ shouldBe (1L to 8L)),
      // An odd number of positions leaves 2 bytes of padding
      read(Seq(add(Some(inlineDv(bitmap(0, 3, 9), 3))))).map(_ shouldBe Seq(1, 2, 4, 5, 6, 7, 8)),
      read(Seq(add(Some(inlineDv(bitmap(0L until 10L*), 10))))).map(_ shouldBe Seq.empty)
    )
  }

  test("only a file without a deletion vector reads as a plain file") {
    val dir = FileSystem.createTempDirectory("uni-delta-dv-read")
    try
      FileSystem.createDirectory(dir.resolve("_delta_log"))
      Seq("a.parquet", "b.parquet").foreach(p => FileSystem.writeBytes(dir.resolve(p), data))
      FileSystem.writeBytes(
        dir.resolve(s"_delta_log/${DeltaWrite.commitName(0)}"),
        utf8(
          (prologue ++ Seq(add(Some(inlineDv(bitmap(1, 2), 2))), add(None, "b.parquet"))).mkString(
            "\n"
          )
        )
      )
      val ds = Parquet.dataset(dir.path)
      try
        ds.files.map(ds.readsAsPlainFile) shouldBe Seq(false, true)
        ds.readRows().size shouldBe 18
      finally
        ds.close()
    finally
      FileSystem.deleteRecursively(dir)
  }

  private def dvFile(vectors: Array[Byte]*): Array[Byte] = vectors.foldLeft(Array[Byte](1))(_ ++ _)

  private val one  = IcebergDeletes.deletionVectorBlob(Array(1L, 2L))
  private val two  = IcebergDeletes.deletionVectorBlob(Array(5L))
  private val uuid = "ab^-aqEH.-t@S}K{vb[*k^"

  test("read vectors in files: by prefix and UUID, and by absolute URI") {
    // The protocol's example of a relative path: the prefix `ab`, then the UUID
    val relative = s"${root}/ab/deletion_vector_d2c639aa-8816-431a-aaf6-d3fe2512ff61.bin"
    val second   = Some(descriptor("u", uuid, two.length - 8, 1, Some(1L + one.length)))
    val absolute = Some(descriptor("p", "s3a://lake/x%20y/dv.bin", one.length - 8, 2, Some(1)))
    all(
      read(Seq(add(second)), relative -> dvFile(one, two)).map(
        _ shouldBe Seq(0, 1, 2, 3, 4, 6, 7, 8, 9)
      ),
      read(Seq(add(absolute)), "s3://lake/x y/dv.bin" -> dvFile(one)).map(
        _ shouldBe Seq(0, 3, 4, 5, 6, 7, 8, 9)
      )
    )
  }

  test("a vector that doesn't match its descriptor fails, and names the data file") {
    val file                                      = "s3://lake/dv.bin"
    def at(offset: Long, size: Long, n: Long = 2) = Seq(
      add(Some(descriptor("p", file, size, n, Some(offset))))
    )
    val size    = one.length - 8L
    val corrupt = dvFile(one)
    corrupt(20) = (corrupt(20) ^ 1).toByte
    val good = file -> dvFile(one)
    all(
      rejects("of s3://lake/t/a.parquet: ", at(1, size, 3), good),
      rejects("it has 2 positions, not 3", at(1, size, 3), good),
      rejects("more than 1 positions", at(1, size, 1), good),
      rejects("doesn't match the blob size", at(1, size - 2), good),
      rejects("outside the file", at(1, size + 100), good),
      rejects("outside the file", at(Long.MaxValue, size), good),
      rejects("bad offset 0", at(0, size), good),
      rejects("checksum mismatch", at(1, size), file -> corrupt),
      rejects(
        "not a deletion vector file of version 1",
        at(1, size),
        file -> (Array[Byte](2) ++ one)
      ),
      rejects("not a deletion vector file of version 1", at(1, size), file -> Array.emptyByteArray),
      rejects("has no offset", Seq(add(Some(descriptor("p", file, size, 2)))), good),
      rejects("it has 2 positions, not 3", Seq(add(Some(inlineDv(bitmap(1, 2), 3))))),
      rejects("inline data has", Seq(add(Some(descriptor("i", "00000", 9, 1))))),
      rejects("not Z85 text", Seq(add(Some(descriptor("i", "\"\"\"\"\"", 4, 1))))),
      rejects("not Z85 text", Seq(add(Some(descriptor("i", "#####", 4, 1))))),
      rejects("too few for a bitmap", Seq(add(Some(descriptor("i", "", 0, 0)))))
    )
  }

  test("a vector of a file without stats is checked against the file's footer") {
    def noStats(positions: Long*) = Seq(
      add(Some(inlineDv(bitmap(positions*), positions.size))).replaceFirst(
        "\"stats\":\"[^}]*}\",",
        ""
      )
    )
    noStats(9).head.contains("numRecords") shouldBe false
    all(
      read(noStats(0, 9)).map(_ shouldBe (1L to 8L)),
      rejects("deletes row 10 of s3://lake/t/a.parquet, which has 10 rows", noStats(0, 10))
    )
  }

  test("limit how many rows vectors delete, before decoding them") {
    val limit = DeltaDeletionVector.MaxDeletedRows
    val dv    = Some(descriptor("i", "00000", 4, limit))
    val half  = Some(descriptor("i", "00000", 4, limit / 2 + 1))
    all(
      rejects("it deletes 11 rows of a file with 10", Seq(add(Some(inlineDv(bitmap(1), 11))))),
      rejects("it deletes row 10 of a file with 10 rows", Seq(add(Some(inlineDv(bitmap(10), 1))))),
      rejects("more than 268435456", Seq(add(Some(descriptor("i", "00000", 4, limit + 1))))),
      rejects("OPTIMIZE", Seq(add(half, rows = limit), add(half, "b.parquet", limit))),
      // The limit itself passes the check, and the vector then fails to decode
      rejects("too few for a bitmap", Seq(add(dv, rows = limit)))
    )
  }

  test(
    "refuse unknown storage types, the older bitmap format, and paths outside the table's bucket"
  ) {
    def path(t: String, p: String) = Seq(add(Some(descriptor(t, p, 40, 6, Some(1)))))
    // The protocol's inline example
    val old = descriptor("i", "wi5b=000010000siXQKl0rr91000f55c8Xg0@@D72lkbi5=-{L", 40, 6)
    all(
      rejects("the storage type 'r'", path("r", "dv.bin")),
      rejects("older bitmap format", Seq(add(Some(old)))),
      rejects("not an absolute URI", path("p", "dv.bin")),
      rejects("not in the same bucket", path("p", "s3://other/dv.bin")),
      rejects("not in the same bucket", path("p", "file:/t/dv.bin")),
      rejects("not in the same bucket", path("p", "s3:///dv.bin")),
      rejects("not in the same bucket", path("p", "://x")),
      rejects("'.' or '..' path segment", path("p", "s3://lake/t/%2e%2e/dv.bin")),
      rejects("'.' or '..' path segment", path("u", s"../x/${uuid.takeRight(20)}")),
      rejects("not a Z85 UUID", path("u", "short"))
    )
  }

  test("refuse a data file that is live twice") {
    val dv = Some(inlineDv(bitmap(1, 2), 2))
    all(
      rejects("more than once", Seq(add(dv), add(None))),
      rejects("more than once", Seq(add(dv), add(Some(inlineDv(bitmap(3), 1))))),
      // The same file by another path
      rejects("more than once", Seq(add(dv), add(None, "s3a://lake/t/a%2Eparquet")))
    )
  }

  test("Z85 decodes what it encodes, and the ZeroMQ example") {
    val hello = Array(0x86, 0x4f, 0xd2, 0x6f, 0xb5, 0x59, 0xf7, 0x5b).map(_.toByte)
    DeltaDeletionVector.Z85.encode(hello) shouldBe "HelloWorld"
    DeltaDeletionVector.Z85.decode("HelloWorld").map(_.toSeq) shouldBe Some(hello.toSeq)
    DeltaDeletionVector.Z85.decode("Hell") shouldBe None
    DeltaDeletionVector.Z85.decode("日本語日本") shouldBe None
  }

end DeltaDeletionVectorReadTest
