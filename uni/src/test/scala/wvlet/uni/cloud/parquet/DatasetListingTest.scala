package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.storage.AzureConfig
import wvlet.uni.cloud.storage.GcsConfig
import wvlet.uni.cloud.storage.ObjectStore
import wvlet.uni.cloud.storage.ObjectUri
import wvlet.uni.cloud.storage.S3Config
import wvlet.uni.http.Http
import wvlet.uni.http.HttpAsyncChannel
import wvlet.uni.http.HttpChannel
import wvlet.uni.http.HttpChannelFactory
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import java.util.concurrent.TimeUnit

/** How much of a root a dataset write lists */
class DatasetListingTest extends UniTest:
  FileSystemInit.init()

  /** Answers S3, GCS, and Azure listings two objects at a time, and nothing else */
  private class Listings(keys: String*):
    var requests: Vector[Request] = Vector.empty

    private def answer(req: Request): Response =
      requests :+= req
      val s3     = req.getQueryParam("list-type").isDefined
      val azure  = req.getQueryParam("comp").contains("list")
      val prefix = req.getQueryParam("prefix").getOrElse("")
      val from   =
        Seq("continuation-token", "marker", "pageToken")
          .flatMap(req.getQueryParam(_))
          .headOption
          .fold(0)(_.toInt)
      val all  = keys.sorted.filter(_.startsWith(prefix))
      val page = all.slice(from, from + 2)
      val next = Option.when(from + 2 < all.size)((from + 2).toString)
      if s3 then
        Response
          .ok
          .withTextContent(
            page
              .map(k => s"<Contents><Key>${k}</Key><Size>1</Size></Contents>")
              .mkString(
                "<ListBucketResult>",
                "",
                next.fold("")(n =>
                  s"<IsTruncated>true</IsTruncated><NextContinuationToken>${n}</NextContinuationToken>"
                ) + "</ListBucketResult>"
              )
          )
      else if azure then
        Response
          .ok
          .withTextContent(
            page
              .map(k =>
                s"<Blob><Name>${k}</Name><Properties><Content-Length>1</Content-Length></Properties></Blob>"
              )
              .mkString(
                "<EnumerationResults><Blobs>",
                "",
                s"</Blobs><NextMarker>${next.getOrElse("")}</NextMarker></EnumerationResults>"
              )
          )
      else
        Response
          .ok
          .withTextContent(
            page
              .map(k => s"""{"name": "${k}", "size": "1"}""")
              .mkString(
                """{"items": [""",
                ",",
                s"]${next.fold("")(n => s""", "nextPageToken": "${n}"""")}}"
              )
          )
      end if

    end answer

    private val factory: HttpChannelFactory =
      new HttpChannelFactory:
        override def newChannel: HttpChannel =
          new HttpChannel:
            override def send(req: Request, config: HttpClientConfig): Response = answer(req)
            override def close(): Unit                                          = ()

        override def newAsyncChannel: HttpAsyncChannel =
          new HttpAsyncChannel:
            // Answers from another stack, as a real client does; immediate answers would nest
            override def send(req: Request, config: HttpClientConfig): Rx[Response] = Rx
              .delay(1, TimeUnit.MILLISECONDS)
              .map(_ => answer(req))

            override def sendStreaming(req: Request, config: HttpClientConfig): Rx[Array[Byte]] =
              throw UnsupportedOperationException("sendStreaming")

            override def close(): Unit = ()

    private val client = Http.client.withChannelFactory(factory).noRetry

    /** Each kind of store, with a root in it */
    val stores: Seq[(ObjectStore, String)] = Seq(
      ObjectStore.s3(
        S3Config().withRegion("us-east-1").withCredentials("k", "s").withHttpClient(client)
      )                                                                 -> "s3://b/t/",
      ObjectStore.gcs(GcsConfig().noCredentials.withHttpClient(client)) -> "gs://b/t/",
      ObjectStore.azure(AzureConfig().withAccount("acct").noCredentials.withHttpClient(client)) ->
        "az://b/t/"
    )

    def countOf[A](body: => A): (A, Int) =
      val before = requests.size
      val a      = body
      (a, requests.size - before)

  end Listings

  private val schema = ParquetSchema.fromColumns(
    "schema",
    Seq(ParquetColumn.required("id", ParquetType.INT32))
  )

  private val files = (0 until 20).map(i => f"t/country=JP/part-${i}%02d.parquet")

  private def list(
      l: Listings,
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  ): Seq[(Seq[String], Int)] = l
    .stores
    .map { (store, root) =>
      l.countOf(DatasetWriterCore.listTarget(store, ObjectUri.parse(root), options).map(_.path))
    }

  test("fail an ErrorIfExists write after one page of files and a look for a table") {
    val l = Listings(files*)
    l.stores
      .foreach { (store, root) =>
        val (e, n) = l.countOf(
          intercept[ParquetException](
            Parquet.newDatasetRecordWriter(store, root, schema, ParquetDatasetWriteOptions.default)
          )
        )
        e.getMessage shouldContain "already holds data files, such as"
        e.getMessage shouldContain "part-00.parquet"
        n shouldBe 3
      }
  }

  test("list the whole root for the other modes") {
    for (paths, n) <- list(
        Listings(files*),
        ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)
      )
    do
      paths.size shouldBe 20
      n shouldBe 10
  }

  test("page past hidden files, and find a table whose folder sorts after the data") {
    val hidden = (0 until 5).map(i => s"t/.tmp/${i}")
    for (paths, n) <- list(Listings(hidden*)) do
      (paths.size, n) shouldBe (5, 3)
    val log   = (0 until 9).map(i => s"t/_delta_log/${i}.json")
    val delta = list(Listings((files.map(_.replace("country=JP", "2026")) ++ log)*))
    delta.map(_._1.count(_.contains("/_delta_log/"))) shouldBe Seq(2, 2, 2)
    delta.map(_._2) shouldBe Seq(3, 3, 3)
    // Manifests sort before the metadata file
    val meta = Seq("a-m0.avro", "b-m0.avro", "c-m0.avro", "v1.metadata.json").map(f =>
      s"t/metadata/${f}"
    )
    val iceberg = list(Listings((files ++ meta)*))
    iceberg.map(_._1.exists(_.endsWith("/metadata/v1.metadata.json"))) shouldBe
      Seq(true, true, true)
  }

  test("list a root that fits in one page once") {
    list(Listings(files.take(2)*)).map(_._2) shouldBe Seq(1, 1, 1)
  }

  test("look for a table only when the format is Auto") {
    for f <- Seq(ParquetTableFormat.Files, ParquetTableFormat.Delta, ParquetTableFormat.Iceberg) do
      list(Listings(files*), ParquetDatasetWriteOptions.default.withTableFormat(f)).map(
        _._2
      ) shouldBe Seq(1, 1, 1)
  }

  test("end the listing of a cached store early") {
    val l             = Listings(files*)
    val (store, root) = l.stores.head
    val options       = ParquetDatasetWriteOptions.default
    val cached        = ObjectStore.cached(store)
    l.countOf(DatasetWriterCore.listTarget(cached, ObjectUri.parse(root), options))._2 shouldBe 3
  }

  for (layout, keys) <- Seq(
      "many files"        -> files,
      "one page of files" -> files.take(2),
      "an Iceberg table"  ->
        (files ++ Seq("a.avro", "b.avro", "v1.metadata.json").map("t/metadata/" + _)),
      "a Delta table" -> (files.map(_.replace("country=JP", "2026")) :+ "t/_delta_log/0.json")
    )
  do
    test(s"list the same files with async calls: ${layout}") {
      val options = ParquetDatasetWriteOptions.default
      val stores  = Listings(keys*).stores
      (stores :+ (ObjectStore.cached(stores.head._1), stores.head._2))
        .map { (store, root) =>
          val uri  = ObjectUri.parse(root)
          val want = DatasetWriterCore.listTarget(store, uri, options)
          DatasetWriterCore.listTargetAsync(store, uri, options).map(_ shouldBe want)
        }
        .reduce[Rx[Any]]((a, b) => a.flatMap(_ => b))
    }

  private def withLinks(body: IOPath => Unit): Unit =
    if IOPath.isWindows || FileSystem.isBrowser then
      skip("Needs symbolic links")
    val base = FileSystem.createTempDirectory("uni-dataset-links")
    try body(base)
    finally FileSystem.deleteRecursively(base)

  private def files(root: IOPath): Seq[(String, Boolean)] =
    ParquetDataset.listLocal(root).map(l => l.segments.mkString("/") -> l.behindLink).sorted

  test("read the files of linked folders") {
    withLinks { base =>
      FileSystem.writeString(base / "root" / "dt=1" / "a.parquet", "a")
      FileSystem.writeString(base / "outside" / "b.parquet", "b")
      FileSystem.writeString(base / "outside" / "sub" / "c.parquet", "c")
      FileSystem.writeString(base / "deep" / "d.parquet", "d")
      FileSystem.createSymlink(base / "root" / "dt=2", base / "outside")
      FileSystem.createSymlink(base / "outside" / "deep", base / "deep")
      FileSystem.createSymlink(base / "root" / "dt=3", base / "gone")
      FileSystem.createSymlink(base / "root" / "dt=1" / "file.parquet", base / "deep" / "d.parquet")
      val expected = Seq(
        "dt=1/a.parquet"      -> false,
        "dt=1/file.parquet"   -> false,
        "dt=2/b.parquet"      -> true,
        "dt=2/deep/d.parquet" -> true,
        "dt=2/sub/c.parquet"  -> true
      )
      files(base / "root") shouldBe expected
      // The root itself may be a link
      FileSystem.createSymlink(base / "linked-root", base / "root")
      files(base / "linked-root") shouldBe expected
    }
  }

  test("read each file once when links form a cycle") {
    withLinks { base =>
      val root = base / "root"
      FileSystem.writeString(root / "x" / "a.parquet", "a")
      FileSystem.writeString(base / "other" / "b.parquet", "b")
      FileSystem.createSymlink(root / "x" / "self", root / "x")
      FileSystem.createSymlink(root / "x" / "to-root", root)
      FileSystem.createSymlink(root / "x" / "above", base)
      FileSystem.createSymlink(root / "x" / "to-other", base / "other")
      FileSystem.createSymlink(base / "other" / "back", root)
      files(root) shouldBe Seq("x/a.parquet" -> false, "x/to-other/b.parquet" -> true)
    }
  }

end DatasetListingTest
