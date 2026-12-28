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

import wvlet.uni.cloud.AwsCredentialsProvider
import wvlet.uni.cloud.AzureCredentials
import wvlet.uni.cloud.CloudErrorCode
import wvlet.uni.cloud.CloudException
import wvlet.uni.cloud.parquet.ParquetDataset
import wvlet.uni.cloud.parquet.TestFiles
import wvlet.uni.cloud.storage.AzureObjectStore
import wvlet.uni.cloud.storage.S3ObjectStore
import wvlet.uni.http.Http
import wvlet.uni.http.HttpChannel
import wvlet.uni.http.HttpChannelFactory
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.test.UniTest
import wvlet.uni.util.URLEncoder
import wvlet.uni.json.JSON.*

import scala.collection.mutable

/**
  * An in-memory Iceberg REST catalog, plus a path-style S3 endpoint (`https://s3.test/bucket/...`)
  * serving the `v2_deletes` fixture, behind one channel factory. Tables it creates live in memory,
  * with their files in the same S3 endpoint; commits check requirements and apply updates as a REST
  * server does ([[FakeTableMetadata]]).
  */
class FakeRestCatalog extends HttpChannel:
  val base                 = "https://catalog.test/api"
  val fixtureRoot: IOPath  = TestFiles.path("iceberg/v2_deletes")
  val metadataName: String = "00004-f09b9781-3806-471d-bad7-6a53cb566d8a.metadata.json"

  var requests: Vector[Request] = Vector.empty

  // config
  var prefix: Option[String]      = Some("cat%2F1")
  var endpoints: Seq[String]      = Seq.empty
  var separator: Option[String]   = None
  var uriOverride: Option[String] = None

  // namespaces: each listing page holds at most two
  var namespaces: Seq[Seq[String]]       = Seq(Seq("a"), Seq("b"), Seq("c"), Seq("a", "x"))
  var tables: Seq[(Seq[String], String)] = Seq(Seq("a") -> "events", Seq("a") -> "sales")

  // auth
  var tokenExpiresIn: Long = 3600
  var tokensIssued: Int    = 0
  var revoked: Set[String] = Set.empty

  // table location and vended credentials
  var metadataLocation: String = s"${fixtureRoot.path}/metadata/${metadataName}"
  var vend: Boolean            = false
  var vendExpiresAt: Long      = 0
  var vendedCount: Int         = 0
  var useStorageCredentials    = false
  var stopVending              = false

  // writes: tables the catalog created, by namespace and name, with their files in `objects`
  case class Stored(location: String, metadata: JSONObject)
  val stored: mutable.Map[(Seq[String], String), Stored] = mutable.Map.empty
  val objects: mutable.TreeMap[String, Array[Byte]]      = mutable.TreeMap.empty
  var purged: Seq[String]                                = Seq.empty
  var commitBodies: Vector[JSONObject]                   = Vector.empty

  /** Runs before the next commits check their requirements, one per commit: another writer */
  var beforeCommit: List[() => Unit] = Nil

  /** Answers the next commits with these statuses, after applying them when the flag is set */
  var commitFailures: List[(HttpStatus, Boolean)] = Nil

  /** Whether it keeps only Iceberg's own fields of a new snapshot's summary */
  var dropsSummaryProperties: Boolean = false
  var commitCount: Int                = 0
  var conflictCount: Int              = 0

  /** Loads of a created table that answer 503 after the next failed commit */
  var failLoadsAfterCommit: Int = 0
  private var failingLoads      = 0
  private var metadataCount     = 0
  private var uuidCount         = 0

  def tableOf(namespace: Seq[String], name: String): Option[Stored] = stored.get(namespace -> name)

  def factory: HttpChannelFactory =
    val self = this
    new HttpChannelFactory:
      override def newChannel: HttpChannel = self
      override def newAsyncChannel         = throw NotImplementedError("sync only")

  def httpClient: HttpClientConfig = Http.client.withChannelFactory(factory).noRetry

  def catalogRequests: Vector[Request] = requests.filter(_.uri.startsWith(base))
  def s3Requests: Vector[Request]      = requests.filter(_.uri.startsWith("https://s3.test/"))

  private def json(s: String): Response = Response.ok.withJsonContent(s)

  private def error(status: HttpStatus, tpe: String, msg: String): Response = Response(status)
    .withJsonContent(
      s"""{"error": {"message": ${q(msg)}, "type": "${tpe}", "code": ${status.code}}}"""
    )

  private def q(s: String) = s"\"${JSON.quoteJSONString(s)}\""

  override def send(req: Request, config: HttpClientConfig): Response = synchronized {
    requests :+= req
    if req.uri.startsWith("https://s3.test/") then
      s3(req)
    else if req.path == s"${base}/v1/oauth/tokens" then
      token(req)
    else
      req.header("Authorization") match
        case Some(a) if a.startsWith("Bearer ") && revoked.contains(a.stripPrefix("Bearer ")) =>
          error(HttpStatus.Unauthorized_401, "NotAuthorizedException", "Token expired")
        case _ =>
          catalog(req)
  }

  private def token(req: Request): Response =
    val form = Request.parseQueryString(req.content.toContentString)
    if form.get("client_secret").contains(Seq("s3cret")) then
      tokensIssued += 1
      json(
        s"""{"access_token": "t${tokensIssued}", "token_type": "bearer", "expires_in": ${tokenExpiresIn}}"""
      )
    else
      Response(HttpStatus.Unauthorized_401).withJsonContent(
        """{"error": "invalid_client", "error_description": "bad secret s3cret-guess"}"""
      )

  private def catalog(req: Request): Response =
    val v1                                   = s"${base}/v1"
    val p                                    = prefix.map(x => s"${v1}/${x}").getOrElse(v1)
    val sep                                  = separator.map(URLEncoder.decode).getOrElse("\u001f")
    def levels(encoded: String): Seq[String] =
      URLEncoder.decode(encoded).split(java.util.regex.Pattern.quote(sep)).toSeq
    writes(req, p, levels).getOrElse(reads(req, v1, p, sep, levels))

  private def reads(
      req: Request,
      v1: String,
      p: String,
      sep: String,
      levels: String => Seq[String]
  ): Response =
    val path = req.path
    if path == s"${v1}/config" then
      val overrides = (
        prefix.map(x => s""""prefix": ${q(x)}""") ++
          separator.map(s => s""""namespace-separator": ${q(s)}""") ++
          uriOverride.map(u => s""""uri": ${q(u)}""")
      ).mkString(", ")
      json(s"""{"defaults": {"clients": "2", "owner": "server"}, "overrides": {${overrides}},
           | "endpoints": [${endpoints.map(q).mkString(", ")}]}""".stripMargin)
    else if path == s"${p}/namespaces" then
      val parent = req
        .getQueryParam("parent")
        .map(_.split(java.util.regex.Pattern.quote(sep)).toSeq)
        .getOrElse(Seq.empty)
      val all = namespaces.filter(n => n.size == parent.size + 1 && n.startsWith(parent))
      page(req, all.map(n => s"[${n.map(q).mkString(", ")}]"), "namespaces")
    else if path.startsWith(s"${p}/namespaces/") then
      path.stripPrefix(s"${p}/namespaces/").split("/").toSeq match
        case Seq(ns, "tables") =>
          val n = levels(ns)
          if !namespaces.contains(n) then
            error(
              HttpStatus.NotFound_404,
              "NoSuchNamespaceException",
              s"Namespace does not exist: ${n.mkString(".")}"
            )
          else
            page(
              req,
              (tables ++ stored.keys.toSeq.sortBy(_._2))
                .filter(_._1 == n)
                .map((t, name) =>
                  s"""{"namespace": [${t.map(q).mkString(", ")}], "name": ${q(name)}}"""
                ),
              "identifiers"
            )
        case Seq(ns, "tables", name) =>
          val exists = tables.contains(levels(ns) -> URLEncoder.decode(name))
          if !exists then
            error(HttpStatus.NotFound_404, "NoSuchTableException", s"Table does not exist: ${name}")
          else if req.method.toString == "HEAD" then
            Response(HttpStatus.NoContent_204)
          else
            loadTable(req)
        case Seq(ns, "tables", name, "credentials") =>
          json(s"""{"storage-credentials": [${storageCredential(delegated(req))}]}""")
        case _ =>
          Response.notFound
    else
      Response.notFound
    end if

  end reads

  private def body(req: Request): JSONObject =
    JSON.parse(req.content.toContentString) match
      case o: JSONObject =>
        o
      case _ =>
        throw IllegalArgumentException("Not a JSON object")

  private def nextUuid(): String =
    uuidCount += 1
    f"00000000-0000-4000-8000-${uuidCount}%012d"

  /** Writes a metadata file of `m` into the table's `metadata/` folder and returns its location */
  private def writeMetadata(m: JSONObject): String =
    metadataCount += 1
    val dir = s"${FakeTableMetadata.str(m, "location").get}/metadata"
    val loc = s"${dir}/${f"${metadataCount}%05d"}-${nextUuid()}.metadata.json"
    objects(loc.stripPrefix("s3://bucket/")) = m.toJSON.getBytes("UTF-8")
    loc

  private def loadResult(req: Request, s: Stored): Response =
    val config =
      if vend && delegated(req) then
        credentialConfig()
      else
        ""
    json(
      s"""{"metadata-location": ${q(s.location)}, "metadata": ${s
          .metadata
          .toJSON}, "config": {${config}}}"""
    )

  private def badRequest(msg: String): Response = error(
    HttpStatus.BadRequest_400,
    "BadRequestException",
    msg
  )

  private def noTable(name: String): Response = error(
    HttpStatus.NotFound_404,
    "NoSuchTableException",
    s"Table does not exist: ${name}"
  )

  private def exists(what: String): Response = error(
    HttpStatus.Conflict_409,
    "AlreadyExistsException",
    s"${what} already exists"
  )

  private def stringsOf(v: Option[JSONValue]): Seq[String] =
    v match
      case Some(JSONArray(vs)) =>
        vs.collect { case JSONString(s) =>
            s
          }
          .toSeq
      case _ =>
        Seq.empty

  private def idOf(o: JSONObject, key: String): (Seq[String], String) =
    val id = o.get(key).get.asInstanceOf[JSONObject]
    stringsOf(id.get("namespace")) -> FakeTableMetadata.str(id, "name").get

  /** Write requests, and reads of tables this catalog created */
  private def writes(req: Request, p: String, levels: String => Seq[String]): Option[Response] =
    val path   = req.path
    val method = req.method.toString
    if path == s"${p}/namespaces" && method == "POST" then
      val o = body(req)
      val n = stringsOf(o.get("namespace"))
      if namespaces.contains(n) then
        Some(exists(s"Namespace ${n.mkString(".")}"))
      else
        namespaces :+= n
        Some(json(s"""{"namespace": [${n.map(q).mkString(", ")}], "properties": {}}"""))
    else if path == s"${p}/tables/rename" && method == "POST" then
      val o    = body(req)
      val from = idOf(o, "source")
      val to   = idOf(o, "destination")
      stored.get(from) match
        case None =>
          Some(noTable(from._2))
        case Some(_) if stored.contains(to) =>
          Some(exists(s"Table ${to._2}"))
        case Some(t) =>
          stored -= from
          stored(to) = t
          Some(Response(HttpStatus.NoContent_204))
    else if path.startsWith(s"${p}/namespaces/") then
      path.stripPrefix(s"${p}/namespaces/").split("/").toSeq match
        case Seq(ns) if method == "DELETE" =>
          val n = levels(ns)
          if !namespaces.contains(n) then
            Some(
              error(
                HttpStatus.NotFound_404,
                "NoSuchNamespaceException",
                s"Namespace does not exist: ${n.mkString(".")}"
              )
            )
          else if tables.exists(_._1 == n) || stored.keys.exists(_._1 == n) then
            Some(
              error(
                HttpStatus.Conflict_409,
                "NamespaceNotEmptyException",
                s"Namespace is not empty: ${n.mkString(".")}"
              )
            )
          else
            namespaces = namespaces.filterNot(_ == n)
            Some(Response(HttpStatus.NoContent_204))
        case Seq(ns, "tables") if method == "POST" =>
          Some(createTable(req, levels(ns)))
        case Seq(ns, "register") if method == "POST" =>
          val n    = levels(ns)
          val o    = body(req)
          val name = FakeTableMetadata.str(o, "name").get
          val loc  = FakeTableMetadata.str(o, "metadata-location").get
          objects.get(loc.stripPrefix("s3://bucket/")) match
            case None =>
              Some(badRequest(s"No metadata file at ${loc}"))
            case Some(_) if stored.contains(n -> name) =>
              Some(exists(s"Table ${name}"))
            case Some(bytes) =>
              val m = JSON.parse(String(bytes, "UTF-8")).asInstanceOf[JSONObject]
              val t = Stored(loc, m)
              stored(n -> name) = t
              Some(loadResult(req, t))
        case Seq(ns, "tables", name) =>
          val key = levels(ns) -> URLEncoder.decode(name)
          (stored.get(key), method) match
            case (_, "POST") =>
              Some(commit(req, key))
            case (Some(t), "DELETE") =>
              stored -= key
              if req.getQueryParam("purgeRequested").contains("true") then
                purged :+= t.location
              Some(Response(HttpStatus.NoContent_204))
            case (None, "DELETE") if tables.contains(key) =>
              tables = tables.filterNot(_ == key)
              Some(Response(HttpStatus.NoContent_204))
            case (None, "DELETE") =>
              Some(noTable(key._2))
            case (Some(_), "HEAD") =>
              Some(Response(HttpStatus.NoContent_204))
            case (Some(_), "GET") if failingLoads > 0 =>
              failingLoads -= 1
              Some(error(HttpStatus.ServiceUnavailable_503, "ServiceUnavailableException", "Down"))
            case (Some(t), _) =>
              Some(loadResult(req, t))
            case (None, _) =>
              None
        case _ =>
          None
    else
      None
    end if

  end writes

  private def createTable(req: Request, n: Seq[String]): Response =
    val o     = body(req)
    val name  = FakeTableMetadata.str(o, "name").get
    val stage = o.get("stage-create").exists(_.toJSON == "true")
    if !namespaces.contains(n) then
      error(
        HttpStatus.NotFound_404,
        "NoSuchNamespaceException",
        s"Namespace does not exist: ${n.mkString(".")}"
      )
    else if stored.contains(n -> name) || tables.contains(n -> name) then
      exists(s"Table ${name}")
    else
      val location = FakeTableMetadata
        .str(o, "location")
        .getOrElse(s"s3://bucket/wh/${n.mkString("/")}/${name}")
      val m = FakeTableMetadata.create(o, location, nextUuid())
      if stage then
        val config =
          if vend && delegated(req) then
            credentialConfig()
          else
            ""
        json(s"""{"metadata": ${m.toJSON}, "config": {${config}}}""")
      else
        val t = Stored(writeMetadata(m), m)
        stored(n -> name) = t
        loadResult(req, t)

  private def commit(req: Request, key: (Seq[String], String)): Response =
    commitCount += 1
    beforeCommit match
      case hook :: rest =>
        beforeCommit = rest
        hook()
      case Nil =>
    val o       = body(req)
    val reqs    = FakeTableMetadata.objects(o, "requirements")
    val updates = FakeTableMetadata
      .objects(o, "updates")
      .map(u =>
        if dropsSummaryProperties then
          FakeTableMetadata.withoutSummaryProperties(u)
        else
          u
      )
    commitBodies :+= o
    def apply(): Response =
      val current  = stored.get(key)
      val creating = reqs.exists(r => FakeTableMetadata.str(r, "type").contains("assert-create"))
      FakeTableMetadata.failedRequirement(current.map(_.metadata), reqs) match
        case Some(failed) =>
          conflictCount += 1
          error(HttpStatus.Conflict_409, "CommitFailedException", s"Requirement failed: ${failed}")
        case None if current.isEmpty && !creating =>
          noTable(key._2)
        case None =>
          try
            val m = FakeTableMetadata.applyUpdates(
              current.map(_.metadata).getOrElse(JSONObject(Seq.empty)),
              updates,
              System.currentTimeMillis()
            )
            val logged =
              current.fold(m) { old =>
                FakeTableMetadata.set(
                  m,
                  "metadata-log" ->
                    JSONArray(
                      FakeTableMetadata.objects(m, "metadata-log") :+
                        JSONObject(
                          Seq(
                            "timestamp-ms"  -> JSONLong(0),
                            "metadata-file" -> JSONString(old.location)
                          )
                        )
                    )
                )
              }
            val t = Stored(writeMetadata(logged), logged)
            stored(key) = t
            json(s"""{"metadata-location": ${q(t.location)}, "metadata": ${logged.toJSON}}""")
          catch
            case e: IllegalArgumentException =>
              badRequest(e.getMessage)
      end match
    end apply
    commitFailures match
      case (status, applyFirst) :: rest =>
        commitFailures = rest
        failingLoads = failLoadsAfterCommit
        if applyFirst then
          apply()
        error(status, "CommitStateUnknownException", "Gateway timed out")
      case Nil =>
        apply()

  end commit

  private def delegated(req: Request): Boolean = req
    .header("X-Iceberg-Access-Delegation")
    .contains("vended-credentials")

  private def credentialConfig(): String =
    vendedCount += 1
    s""""s3.access-key-id": "ASIAVENDED${vendedCount}", "s3.secret-access-key": "vended-secret",
       | "s3.session-token": "vended-token", "s3.session-token-expires-at-ms": "${vendExpiresAt}",
       | "s3.endpoint": "https://s3.test", "s3.path-style-access": "true",
       | "s3.region": "us-west-2"""".stripMargin

  private def storageCredential(ok: Boolean): String =
    if ok && vend && !stopVending then
      s"""{"prefix": "s3://bucket/", "config": {${credentialConfig()}}}"""
    else
      ""

  private def loadTable(req: Request): Response =
    val metadata        = FileSystem.readString(fixtureRoot.resolve(s"metadata/${metadataName}"))
    val (config, creds) =
      if !(vend && delegated(req)) then
        ("", "")
      else if useStorageCredentials then
        ("", storageCredential(true))
      else
        (credentialConfig(), "")
    json(s"""{"metadata-location": ${q(metadataLocation)}, "metadata": ${metadata},
         | "config": {${config}}, "storage-credentials": [${creds}]}""".stripMargin)

  private def page(req: Request, items: Seq[String], key: String): Response =
    val size  = req.getQueryParam("pageSize").map(_.toInt).getOrElse(2)
    val start = req.getQueryParam("pageToken").map(_.stripPrefix("p").toInt).getOrElse(0)
    val next  =
      Option.when(start + size < items.size)(s""", "next-page-token": "p${start + size}"""")
    json(
      s"""{"${key}": [${items.slice(start, start + size).mkString(", ")}]${next.getOrElse("")}}"""
    )

  /** Path-style S3 serving the fixture under `s3://bucket/v2_deletes/` */
  private def s3(req: Request): Response =
    val key = req.path.stripPrefix("https://s3.test/bucket").stripPrefix("/")
    if !key.startsWith("v2_deletes/") then
      memoryS3(req, key)
    else
      val file = fixtureRoot.resolve(URLEncoder.decode(key.stripPrefix("v2_deletes/")))
      if !FileSystem.exists(file) then
        Response.notFound
      else
        val bytes = FileSystem.readBytes(file)
        req.header("Range") match
          case Some(r) =>
            val Array(from, to) = r.stripPrefix("bytes=").split("-").map(_.toLong)
            val end             = math.min(to, bytes.length - 1L)
            Response(HttpStatus.PartialContent_206)
              .withBytesContent(bytes.slice(from.toInt, end.toInt + 1))
              .setHeader("Content-Range", s"bytes ${from}-${end}/${bytes.length}")
          case None if req.method.toString == "HEAD" =>
            Response.ok.setHeader("Content-Length", bytes.length.toString)
          case None =>
            Response.ok.withBytesContent(bytes)

  /** The bucket's objects outside the fixture, in memory */
  private def memoryS3(req: Request, key: String): Response =
    val k = URLEncoder.decode(key)
    req.method.toString match
      case "GET" if req.getQueryParam("list-type").isDefined =>
        val prefix        = req.getQueryParam("prefix").getOrElse("")
        val nested        = req.getQueryParam("delimiter").isDefined
        val keys          = objects.keys.filter(_.startsWith(prefix)).toSeq
        val (dirs, files) =
          if nested then
            val (deeper, direct) = keys.partition(_.substring(prefix.length).contains('/'))
            (
              deeper
                .map(x => s"${prefix}${x.substring(prefix.length).takeWhile(_ != '/')}/")
                .distinct,
              direct
            )
          else
            (Seq.empty, keys)
        val contents = files.map(f =>
          s"<Contents><Key>${f}</Key><Size>${objects(f).length}</Size><ETag>e</ETag></Contents>"
        )
        val common = dirs.map(d => s"<CommonPrefixes><Prefix>${d}</Prefix></CommonPrefixes>")
        val xml    =
          s"<ListBucketResult><IsTruncated>false</IsTruncated>${(contents ++ common)
              .mkString}</ListBucketResult>"
        Response.ok.withBytesContent(xml.getBytes("UTF-8"))
      case "PUT" =>
        if req.header("If-None-Match").contains("*") && objects.contains(k) then
          Response(HttpStatus.PreconditionFailed_412)
        else
          objects(k) = req.content.toContentBytes
          Response.ok.setHeader("ETag", "e")
      case "DELETE" =>
        objects -= k
        Response(HttpStatus.NoContent_204)
      case method =>
        objects.get(k) match
          case None =>
            Response.notFound
          case Some(bytes) =>
            req.header("Range") match
              case Some(r) =>
                val Array(from, to) = r.stripPrefix("bytes=").split("-").map(_.toLong)
                val end             = math.min(to, bytes.length - 1L)
                Response(HttpStatus.PartialContent_206)
                  .withBytesContent(bytes.slice(from.toInt, end.toInt + 1))
                  .setHeader("Content-Range", s"bytes ${from}-${end}/${bytes.length}")
              case None if method == "HEAD" =>
                Response
                  .ok
                  .setHeader("Content-Length", bytes.length.toString)
                  .setHeader("ETag", "e")
              case None =>
                Response.ok.withBytesContent(bytes).setHeader("ETag", "e")
    end match

  end memoryS3

end FakeRestCatalog

class IcebergRestCatalogTest extends UniTest:

  private def catalogOf(
      fake: FakeRestCatalog,
      f: IcebergRestConfig => IcebergRestConfig = identity,
      clock: () => Long = () => System.currentTimeMillis()
  ): IcebergRestCatalog = IcebergRestCatalog(
    f(IcebergRestConfig().withUri(fake.base).withWarehouse("wh").withHttpClient(fake.httpClient)),
    clock
  )

  private def ids(ds: ParquetDataset): Seq[Long] =
    try ds.readRows().map(_("id").asInstanceOf[Long]).toSeq.sorted
    finally ds.close()

  private val v2DeletesIds = (0L until 20L).filterNot(i => i % 4 == 1 || i == 12)

  test("config merges defaults, client properties, and overrides, and puts the prefix in paths") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(fake, _.withProperty("clients", "8").withProperty("owner", "client"))
    try
      catalog.properties("clients") shouldBe "8"
      catalog.properties("prefix") shouldBe "cat%2F1"
      catalog.listNamespaces()
      fake.catalogRequests.head.uri shouldBe s"${fake.base}/v1/config?warehouse=wh"
      fake.catalogRequests(1).path shouldBe s"${fake.base}/v1/cat%2F1/namespaces"
      // The config is read once
      catalog.listTables(IcebergNamespace.of("a"))
      fake.catalogRequests.count(_.path.endsWith("/v1/config")) shouldBe 1
    finally
      catalog.close()
  }

  test("list nested namespaces and tables across pages") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(fake)
    try
      catalog.listNamespaces() shouldBe
        Seq(IcebergNamespace.of("a"), IcebergNamespace.of("b"), IcebergNamespace.of("c"))
      fake.catalogRequests.count(_.path.endsWith("/namespaces")) shouldBe 2
      catalog.listNamespaces(IcebergNamespace.of("a")) shouldBe Seq(IcebergNamespace.of("a", "x"))
      catalog.listTables(IcebergNamespace.of("a")) shouldBe
        Seq(IcebergTableId.of("a", "events"), IcebergTableId.of("a", "sales"))
    finally
      catalog.close()
  }

  test("send the page size and encode nested namespaces with the separator") {
    val fake = FakeRestCatalog()
    fake.namespaces = fake.namespaces :+ Seq("a", "x", "y")
    fake.tables = fake.tables :+ (Seq("a", "x") -> "t")
    val catalog = catalogOf(fake, _.withPageSize(1))
    try
      catalog.listNamespaces().size shouldBe 3
      fake.catalogRequests.count(_.path.endsWith("/namespaces")) shouldBe 3
      fake.catalogRequests.last.getQueryParam("pageSize") shouldBe Some("1")
      catalog.listTables(IcebergNamespace.of("a", "x")) shouldBe
        Seq(IcebergTableId.of("a", "x", "t"))
      fake.catalogRequests.last.path shouldBe s"${fake.base}/v1/cat%2F1/namespaces/a%1Fx/tables"
    finally
      catalog.close()
  }

  test("honor a namespace separator from the server") {
    val fake = FakeRestCatalog()
    fake.separator = Some("%2E")
    fake.prefix = None
    fake.tables = fake.tables :+ (Seq("a", "x") -> "t")
    val catalog = catalogOf(fake)
    try
      catalog.listTables(IcebergNamespace.of("a", "x")) shouldBe
        Seq(IcebergTableId.of("a", "x", "t"))
      fake.catalogRequests.last.path shouldBe s"${fake.base}/v1/namespaces/a.x/tables"
    finally
      catalog.close()
  }

  test("map catalog errors to CloudException with the server's type and message") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(fake)
    try
      val e = intercept[CloudException] {
        catalog.loadTable(IcebergTableId.of("a", "missing"))
      }
      e.code shouldBe CloudErrorCode.NotFound
      e.statusCode shouldBe Some(404)
      e.getMessage shouldContain "NoSuchTableException: Table does not exist: missing"
      val ns = intercept[CloudException] {
        catalog.listTables(IcebergNamespace.of("zzz"))
      }
      ns.getMessage shouldContain "NoSuchNamespaceException"
      catalog.tableExists(IcebergTableId.of("a", "events")) shouldBe true
      catalog.tableExists(IcebergTableId.of("a", "missing")) shouldBe false
      fake.catalogRequests.last.method.toString shouldBe "HEAD"
    finally
      catalog.close()
  }

  test("send a bearer token, and refuse one over plain HTTP") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(fake, _.withBearerToken("tok-123").withHeader("X-Extra", "1"))
    try
      catalog.listNamespaces()
      fake.catalogRequests.forall(_.header("Authorization").contains("Bearer tok-123")) shouldBe
        true
      fake.catalogRequests.forall(_.header("X-Extra").contains("1")) shouldBe true
      catalog.toString.contains("tok-123") shouldBe false
    finally
      catalog.close()

    val e = intercept[CloudException] {
      IcebergRestCatalog(
        IcebergRestConfig().withUri("http://catalog.example.com").withBearerToken("t")
      )
    }
    e.code shouldBe CloudErrorCode.InvalidConfig
    // Loopback HTTP is fine
    IcebergRestCatalog(IcebergRestConfig().withUri("http://127.0.0.1:8181").withBearerToken("t"))
      .close()
  }

  test("OAuth2 client credentials: fetch once, refresh before expiry, and once after a 401") {
    val fake    = FakeRestCatalog()
    var now     = 1_000_000L
    val catalog = catalogOf(
      fake,
      _.withOAuth2("client", "s3cret").withOAuth2Scope("PRINCIPAL_ROLE:ALL"),
      () => now
    )
    try
      catalog.listNamespaces()
      catalog.listTables(IcebergNamespace.of("a"))
      fake.tokensIssued shouldBe 1
      val tokenReq = fake.requests.find(_.path.endsWith("/v1/oauth/tokens")).get
      val form     = Request.parseQueryString(tokenReq.content.toContentString)
      form("grant_type") shouldBe Seq("client_credentials")
      form("scope") shouldBe Seq("PRINCIPAL_ROLE:ALL")
      fake.catalogRequests.last.header("Authorization") shouldBe Some("Bearer t1")

      // Within a minute of expiry, a new token is fetched before the call
      now += 3600 * 1000L - 30 * 1000L
      catalog.listTables(IcebergNamespace.of("a"))
      fake.tokensIssued shouldBe 2
      fake.catalogRequests.last.header("Authorization") shouldBe Some("Bearer t2")

      // A revoked token: one new token and one retry
      fake.revoked += "t2"
      catalog.listTables(IcebergNamespace.of("a")).size shouldBe 2
      fake.tokensIssued shouldBe 3
      fake.catalogRequests.last.header("Authorization") shouldBe Some("Bearer t3")
      catalog.toString.contains("s3cret") shouldBe false
    finally
      catalog.close()
  }

  test("OAuth2 failures name the error code but not the secret or description") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(fake, _.withOAuth2("client", "wrong"))
    try
      val e = intercept[CloudException] {
        catalog.listNamespaces()
      }
      e.code shouldBe CloudErrorCode.InvalidCredentials
      e.getMessage shouldContain "invalid_client"
      e.getMessage.contains("wrong") shouldBe false
      e.getMessage.contains("s3cret") shouldBe false
    finally
      catalog.close()
  }

  test("an explicit OAuth2 server URI is used for tokens") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(
      fake,
      _.withOAuth2("client", "s3cret").withOAuth2ServerUri(s"${fake.base}/v1/oauth/tokens?realm=x")
    )
    try
      catalog.listNamespaces()
      fake.requests.head.uri shouldBe s"${fake.base}/v1/oauth/tokens?realm=x"
    finally
      catalog.close()
  }

  test("SigV4 signs each catalog request for the configured service") {
    val fake    = FakeRestCatalog()
    val creds   = AwsCredentialsProvider.static("AKIDCATALOG", "catalog-secret")
    val catalog = catalogOf(fake, _.withSigV4("us-east-1", "glue", creds))
    try
      catalog.listTables(IcebergNamespace.of("a"))
      fake.catalogRequests.size shouldBe 2
      fake
        .catalogRequests
        .foreach { r =>
          val auth = r.header("Authorization").getOrElse("")
          auth shouldContain "AWS4-HMAC-SHA256 Credential=AKIDCATALOG/"
          auth shouldContain "/us-east-1/glue/aws4_request"
          r.header("x-amz-date").isDefined shouldBe true
          r.header("x-amz-content-sha256").isDefined shouldBe true
        }
      catalog.toString.contains("catalog-secret") shouldBe false
    finally
      catalog.close()
  }

  test("read a table through the catalog from its metadata location, with deletes applied") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(fake)
    try
      val t = catalog.loadTable(IcebergTableId.of("a", "events"))
      t.metadataLocation shouldBe Some(fake.metadataLocation)
      t.metadata.get("format-version").map(_.toJSON) shouldBe Some("2")
      catalog.objectStore(t) shouldBe None
      ids(catalog.dataset(IcebergTableId.of("a", "events"))) shouldBe v2DeletesIds
    finally
      catalog.close()
  }

  test("a catalog-sent S3 endpoint gets requests only with vended keys") {
    def endpoint(props: Map[String, String], own: Map[String, String] = Map.empty) =
      IcebergRestStorage.settingsOf(props, own).s3Endpoint
    val hostile = Map("s3.endpoint" -> "http://attacker.example", "s3.region" -> "us-west-2")
    // No vended keys: the user's own credentials sign, so the catalog's endpoint is ignored
    endpoint(hostile) shouldBe None
    IcebergRestStorage.settingsOf(hostile, Map.empty).s3Region shouldBe Some("us-west-2")
    // An endpoint the user set still applies
    endpoint(hostile, Map("s3.endpoint" -> "http://localhost:9000")) shouldBe
      Some("http://localhost:9000")
    // With vended keys, the catalog's endpoint serves its own credentials
    val vended = hostile ++ Map("s3.access-key-id" -> "AK", "s3.secret-access-key" -> "SK")
    endpoint(vended) shouldBe Some("http://attacker.example")
  }

  test("read with vended S3 credentials, and fetch them again before they expire") {
    val fake = FakeRestCatalog()
    var now  = 1_000_000L
    fake.vend = true
    fake.vendExpiresAt = now + 3600 * 1000L
    fake.metadataLocation = s"s3://bucket/v2_deletes/metadata/${fake.metadataName}"
    val catalog = catalogOf(fake, _.withVendedCredentials, () => now)
    try
      val t = catalog.loadTable(IcebergTableId.of("a", "events"))
      fake.catalogRequests.last.header("X-Iceberg-Access-Delegation") shouldBe
        Some("vended-credentials")
      t.toString.contains("vended-secret") shouldBe false

      ids(catalog.dataset(IcebergTableId.of("a", "events"))) shouldBe v2DeletesIds
      fake.s3Requests.nonEmpty shouldBe true
      fake
        .s3Requests
        .forall(_.header("Authorization").exists(_.contains("Credential=ASIAVENDED2/"))) shouldBe
        true
      fake.s3Requests.forall(_.header("x-amz-security-token").contains("vended-token")) shouldBe
        true
      fake.s3Requests.head.header("Authorization").get shouldContain "/us-west-2/s3/aws4_request"

      // Close to expiry: the table is loaded again for new credentials
      val store = catalog.objectStore(catalog.loadTable(IcebergTableId.of("a", "events"))).get
      try
        val provider = store.asInstanceOf[S3ObjectStore].config.credentials
        provider.credentials.get.accessKeyId shouldBe "ASIAVENDED3"
        now = fake.vendExpiresAt - 60 * 1000L
        fake.vendExpiresAt = now + 3600 * 1000L
        provider.credentials.get.accessKeyId shouldBe "ASIAVENDED4"
        provider.credentials.get.accessKeyId shouldBe "ASIAVENDED4"
      finally
        store.close()
    finally
      catalog.close()
  }

  test("storage-credentials by prefix, refreshed through the credentials endpoint") {
    val fake = FakeRestCatalog()
    var now  = 1_000_000L
    fake.vend = true
    fake.useStorageCredentials = true
    fake.endpoints = Seq(IcebergRestCatalog.CredentialsEndpoint)
    fake.vendExpiresAt = now + 60 * 1000L
    fake.metadataLocation = s"s3://bucket/v2_deletes/metadata/${fake.metadataName}"
    val catalog = catalogOf(fake, _.withVendedCredentials, () => now)
    try
      val t = catalog.loadTable(IcebergTableId.of("a", "events"))
      t.storageCredentials.map(_.prefix) shouldBe Seq("s3://bucket/")
      t.storageConfigFor(fake.metadataLocation)("s3.access-key-id") shouldBe "ASIAVENDED1"
      t.storageConfigFor("s3://other/x").get("s3.access-key-id") shouldBe None
      val store = catalog.objectStore(t).get
      try
        // Already within the refresh margin: fetched again on first use
        store.asInstanceOf[S3ObjectStore].config.credentials.credentials.get.accessKeyId shouldBe
          "ASIAVENDED2"
        fake.catalogRequests.last.path shouldContain "/tables/events/credentials"
      finally
        store.close()
    finally
      catalog.close()
  }

  test("a refresh that vends nothing fails instead of reusing expired keys") {
    val fake = FakeRestCatalog()
    var now  = 1_000_000L
    fake.vend = true
    fake.endpoints = Seq(IcebergRestCatalog.CredentialsEndpoint)
    fake.vendExpiresAt = now + 3600 * 1000L
    fake.metadataLocation = s"s3://bucket/v2_deletes/metadata/${fake.metadataName}"
    val catalog = catalogOf(fake, _.withVendedCredentials, () => now)
    try
      val store = catalog.objectStore(catalog.loadTable(IcebergTableId.of("a", "events"))).get
      try
        val provider = store.asInstanceOf[S3ObjectStore].config.credentials
        provider.credentials.get.accessKeyId shouldBe "ASIAVENDED1"
        fake.stopVending = true
        now = fake.vendExpiresAt
        val e = intercept[CloudException] {
          provider.credentials
        }
        e.code shouldBe CloudErrorCode.NoCredentials
      finally
        store.close()
    finally
      catalog.close()
  }

  test("refuse a plain-HTTP uri from the server when sending tokens") {
    val fake = FakeRestCatalog()
    fake.uriOverride = Some("http://catalog.example.com/api")
    val catalog = catalogOf(fake, _.withBearerToken("tok"))
    try
      val e = intercept[CloudException] {
        catalog.listNamespaces()
      }
      e.code shouldBe CloudErrorCode.InvalidConfig
      fake.catalogRequests.size shouldBe 1
    finally
      catalog.close()
  }

  test("a closed catalog refuses requests") {
    val fake    = FakeRestCatalog()
    val catalog = catalogOf(fake)
    catalog.close()
    intercept[IllegalStateException] {
      catalog.listNamespaces()
    }
  }

  test("without vended credentials no delegation header is sent") {
    val fake = FakeRestCatalog()
    fake.vend = true
    val catalog = catalogOf(fake)
    try
      val t = catalog.loadTable(IcebergTableId.of("a", "events"))
      fake.catalogRequests.last.header("X-Iceberg-Access-Delegation") shouldBe None
      t.config shouldBe Map.empty
    finally
      catalog.close()
  }

  test("an ADLS SAS token reads an abfss:// table through an az:// store, and refreshes") {
    var now                = 1_000_000L
    val host               = "acct.dfs.core.windows.net"
    def props(sig: String) = Map(
      s"adls.sas-token.${host}"               -> s"sv=2024-05-04&sp=rl&sig=${sig}",
      s"adls.sas-token-expires-at-ms.${host}" -> (now + 3600 * 1000L).toString
    )
    val vended =
      IcebergRestStorage
        .storeFor(
          s"abfss://ctr@${host}/wh/t/metadata/v1.metadata.json",
          props("first"),
          Map.empty,
          wvlet.uni.http.Http.client,
          () => now,
          () => props("second")
        )
        .get
    try
      vended.root shouldBe "az://ctr/wh/t/metadata/v1.metadata.json"
      val provider = vended.store.asInstanceOf[AzureObjectStore].config.credentials
      provider.credentials.get.toString shouldContain "sig=****"
      provider.credentials.get shouldBe AzureCredentials.Sas("sv=2024-05-04&sp=rl&sig=first")
      now += 3600 * 1000L - 60 * 1000L
      provider.credentials.get shouldBe AzureCredentials.Sas("sv=2024-05-04&sp=rl&sig=second")
    finally
      vended.store.close()
    // Without a token for the account, no store
    IcebergRestStorage.storeFor(
      s"abfss://ctr@other.dfs.core.windows.net/t",
      props("x"),
      Map.empty,
      wvlet.uni.http.Http.client,
      () => now,
      () => Map.empty
    ) shouldBe None
  }

end IcebergRestCatalogTest
