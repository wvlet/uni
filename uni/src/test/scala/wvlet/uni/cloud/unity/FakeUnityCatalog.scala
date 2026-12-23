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
import wvlet.uni.cloud.iceberg.FakeRestCatalog
import wvlet.uni.cloud.parquet.TestFiles
import wvlet.uni.http.Http
import wvlet.uni.http.HttpChannel
import wvlet.uni.http.HttpChannelFactory
import wvlet.uni.http.HttpClientConfig
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath
import wvlet.uni.io.ListOptions
import wvlet.uni.json.JSON
import wvlet.uni.util.Base64
import wvlet.uni.util.URLEncoder

/**
  * An in-memory Unity Catalog (`https://uc.test`), its Iceberg REST endpoint (a [[FakeRestCatalog]]
  * under `/api/2.1/unity-catalog/iceberg-rest`), and S3 (virtual-hosted, `bucket.s3.<region>
  * .amazonaws.com`) and Azure Blob (`acct.blob.core.windows.net`) endpoints that serve the Delta
  * fixtures under `parquet/delta` as `delta/...`, behind one channel factory. The Iceberg fake's
  * path-style S3 (`https://s3.test/bucket/...`) serves its written tables, and S3 keys under
  * `written/` are kept in memory for Parquet writes.
  */
class FakeUnityCatalog extends HttpChannel:
  val base = "https://uc.test"
  val api  = s"${base}/api/2.1/unity-catalog"

  var requests: Vector[Request] = Vector.empty

  // catalogs and schemas: each listing page holds at most two
  val catalogs: Seq[String]               = Seq("main", "dev", "sandbox")
  var schemas: Map[String, Seq[String]]   = Map("main" -> Seq("sales", "a", "ops"))
  var tables: Map[String, String]         = Map.empty // full name -> TableInfo JSON
  var hasExistsEndpoint: Boolean          = true
  var acceptedTokens: Option[Set[String]] = None

  // OAuth M2M
  var tokenExpiresIn: Long = 3600
  var tokensIssued: Int    = 0
  var revoked: Set[String] = Set.empty

  // temporary credentials
  var vendExpiresAt: Long        = System.currentTimeMillis() + 3600 * 1000L
  var vendedCount: Int           = 0
  var vendNothing: Boolean       = false
  var denyVending: Boolean       = false
  var vendBodies: Vector[String] = Vector.empty
  var denyWrites: Boolean        = false
  // Vends a GCP token whatever the location, to test a mismatch with an s3:// table
  var vendGcsOnly: Boolean = false
  // OSS Unity Catalog's S3-compatible storage: Some(true) vends keys with the location's endpoint
  // (static-key), Some(false) the endpoint alone (endpoint-only)
  var s3CompatibleKeys: Option[Boolean] = None
  // Sends external_location_settings of a kind Uni doesn't read
  var unknownLocationSettings: Boolean = false

  // create and delete requests, as sent
  var createBodies: Vector[String] = Vector.empty
  var deleted: Vector[String]      = Vector.empty

  val iceberg: FakeRestCatalog =
    new FakeRestCatalog:
      override val base = s"${FakeUnityCatalog.this.api}/iceberg-rest"

  private val deltaRoot: IOPath = TestFiles.path("delta")

  /** The region of the S3 buckets: requests to another one get S3's 301 */
  var bucketRegion: Option[String] = None

  /** Objects served besides the fixtures, by key, such as a hand-written Delta log */
  var extraObjects: Map[String, Array[Byte]] = Map.empty

  def addTable(
      fullName: String,
      format: Option[String],
      location: Option[String],
      properties: Map[String, String] = Map.empty,
      tableType: String = "EXTERNAL"
  ): Unit =
    val Array(c, s, n) = fullName.split("\\.")
    tables += fullName ->
      s"""{"name": ${q(n)}, "catalog_name": ${q(c)}, "schema_name": ${q(s)},
         | "table_type": ${q(tableType)}, "table_id": ${q(s"id-${fullName}")},
         | ${format.map(f => s""""data_source_format": ${q(f)},""").getOrElse("")}
         | ${location.map(l => s""""storage_location": ${q(l)},""").getOrElse("")}
         | "properties": {${properties.map((k, v) => s"${q(k)}: ${q(v)}").mkString(", ")}},
         | "columns": [
         |   {"name": "id", "type_text": "bigint", "type_name": "LONG", "position": 0, "nullable": false},
         |   {"name": "dt", "type_text": "date", "type_name": "DATE", "position": 2, "partition_index": 0}
         | ]}""".stripMargin

  def factory: HttpChannelFactory =
    val self = this
    new HttpChannelFactory:
      override def newChannel: HttpChannel = self
      override def newAsyncChannel         = throw NotImplementedError("sync only")

  def httpClient: HttpClientConfig = Http.client.withChannelFactory(factory).noRetry

  def catalogRequests: Vector[Request] = requests.filter(_.uri.startsWith(api))
  def s3Requests: Vector[Request]      = requests.filter(r =>
    r.uri.contains(".amazonaws.com/") || r.uri.startsWith(FakeUnityCatalog.S3CompatibleEndpoint)
  )

  def azureRequests: Vector[Request] = requests.filter(_.uri.contains(".blob.core.windows.net/"))

  private def q(s: String) = s"\"${JSON.quoteJSONString(s)}\""

  private def json(s: String): Response = Response.ok.withJsonContent(s)

  private def error(status: HttpStatus, code: String, msg: String): Response = Response(status)
    .withJsonContent(s"""{"error_code": ${q(code)}, "message": ${q(msg)}, "details": []}""")

  override def send(req: Request, config: HttpClientConfig): Response =
    val forIceberg = synchronized {
      requests :+= req
      req.uri.startsWith(iceberg.base) || req.uri.startsWith("https://s3.test/")
    }
    if forIceberg then
      iceberg.send(req, config)
    else
      synchronized {
        if req.uri.contains(".amazonaws.com/") ||
          req.uri.startsWith(FakeUnityCatalog.S3CompatibleEndpoint)
        then
          s3(req)
        else if req.uri.contains(".blob.core.windows.net/") then
          azure(req)
        else if req.path == s"${base}/oidc/v1/token" then
          token(req)
        else
          val bearer = req.header("Authorization").map(_.stripPrefix("Bearer "))
          if bearer.exists(revoked.contains) ||
            acceptedTokens.exists(ok => !bearer.exists(ok.contains))
          then
            error(HttpStatus.Unauthorized_401, "UNAUTHENTICATED", "Invalid access token")
          else
            catalog(req)
      }

  private def token(req: Request): Response =
    val form  = Request.parseQueryString(req.content.toContentString)
    val basic = req
      .header("Authorization")
      .filter(_.startsWith("Basic "))
      .map(a => String(Base64.decode(a.stripPrefix("Basic ")), "UTF-8"))
    if basic.contains("client:s3cret") && form.get("grant_type").contains(Seq("client_credentials"))
    then
      tokensIssued += 1
      acceptedTokens = acceptedTokens.map(_ + s"t${tokensIssued}")
      json(
        s"""{"access_token": "t${tokensIssued}", "token_type": "Bearer", "expires_in": ${tokenExpiresIn}, "scope": "all-apis"}"""
      )
    else
      Response(HttpStatus.Unauthorized_401).withJsonContent(
        """{"error": "invalid_client", "error_description": "Client authentication failed for s3cret-guess"}"""
      )

  private def page(req: Request, items: Seq[String], key: String): Response =
    val start = req.getQueryParam("page_token").map(_.stripPrefix("p").toInt).getOrElse(0)
    val size  = req.getQueryParam("max_results").map(_.toInt).getOrElse(2)
    val next  =
      if start + size < items.size then
        s""", "next_page_token": "p${start + size}""""
      else
        ""
    json(s"""{${q(key)}: [${items.slice(start, start + size).mkString(", ")}]${next}}""")

  private def catalog(req: Request): Response =
    val path = req.path
    val get  = req.method.toString == "GET"
    if get && path == s"${api}/catalogs" then
      page(req, catalogs.map(c => s"""{"name": ${q(c)}, "comment": "c ${c}"}"""), "catalogs")
    else if get && path == s"${api}/schemas" then
      val c = req.getQueryParam("catalog_name").getOrElse("")
      if !catalogs.contains(c) then
        error(HttpStatus.NotFound_404, "CATALOG_DOES_NOT_EXIST", s"Catalog '${c}' does not exist.")
      else
        page(
          req,
          schemas.getOrElse(c, Nil).map(s => s"""{"name": ${q(s)}, "catalog_name": ${q(c)}}"""),
          "schemas"
        )
    else if get && path == s"${api}/tables" then
      val prefix =
        s"${req.getQueryParam("catalog_name").getOrElse("")}.${req
            .getQueryParam("schema_name")
            .getOrElse("")}."
      page(req, tables.toSeq.sortBy(_._1).filter(_._1.startsWith(prefix)).map(_._2), "tables")
    else if get && path.startsWith(s"${api}/tables/") then
      path.stripPrefix(s"${api}/tables/").split("/").toSeq match
        case Seq(name) =>
          val n = URLEncoder.decode(name)
          tables
            .get(n)
            .map(json)
            .getOrElse(
              error(
                HttpStatus.NotFound_404,
                "TABLE_DOES_NOT_EXIST",
                s"Table '${n}' does not exist."
              )
            )
        case Seq(name, "exists") if hasExistsEndpoint =>
          json(s"""{"table_exists": ${tables.contains(URLEncoder.decode(name))}}""")
        case _ =>
          error(HttpStatus.NotFound_404, "NOT_FOUND", "No such endpoint")
    else if !get && path == s"${api}/temporary-table-credentials" then
      vend(req)
    else if req.method.toString == "POST" && path == s"${api}/schemas" then
      createSchema(req)
    else if req.method.toString == "DELETE" && path.startsWith(s"${api}/schemas/") then
      dropSchema(req, URLEncoder.decode(path.stripPrefix(s"${api}/schemas/")))
    else if req.method.toString == "POST" && path == s"${api}/tables" then
      createTable(req)
    else if req.method.toString == "DELETE" && path.startsWith(s"${api}/tables/") then
      val n = URLEncoder.decode(path.stripPrefix(s"${api}/tables/"))
      if tables.contains(n) then
        tables -= n
        deleted :+= n
        json("{}")
      else
        error(HttpStatus.NotFound_404, "TABLE_DOES_NOT_EXIST", s"Table '${n}' does not exist.")
    else
      error(HttpStatus.NotFound_404, "NOT_FOUND", s"No route for ${path}")
    end if

  end catalog

  private def field(o: JSON.JSONObject, key: String): String = o
    .get(key)
    .collect { case JSON.JSONString(s) =>
      s
    }
    .getOrElse("")

  private def createSchema(req: Request): Response =
    val body = req.content.toContentString
    createBodies :+= body
    val o    = JSON.parse(body).asInstanceOf[JSON.JSONObject]
    val c    = field(o, "catalog_name")
    val name = field(o, "name")
    if !catalogs.contains(c) then
      error(HttpStatus.NotFound_404, "CATALOG_DOES_NOT_EXIST", s"Catalog '${c}' does not exist.")
    else if schemas.getOrElse(c, Nil).contains(name) then
      error(HttpStatus.Conflict_409, "SCHEMA_ALREADY_EXISTS", s"Schema '${c}.${name}' exists.")
    else
      schemas += c -> (schemas.getOrElse(c, Nil) :+ name)
      json(s"""{"name": ${q(name)}, "catalog_name": ${q(c)}}""")

  private def dropSchema(req: Request, full: String): Response =
    val Array(c, name) = full.split("\\.")
    if !schemas.getOrElse(c, Nil).contains(name) then
      error(HttpStatus.NotFound_404, "SCHEMA_DOES_NOT_EXIST", s"Schema '${full}' does not exist.")
    else if tables.keys.exists(_.startsWith(s"${full}.")) &&
      !req.getQueryParam("force").contains("true")
    then
      error(HttpStatus.BadRequest_400, "SCHEMA_NOT_EMPTY", s"Schema '${full}' is not empty.")
    else
      schemas += c -> schemas(c).filterNot(_ == name)
      tables = tables.filterNot(_._1.startsWith(s"${full}."))
      deleted :+= full
      json("{}")

  /** Stores the request as the table, as open-source Unity Catalog does for an external table */
  private def createTable(req: Request): Response =
    val body = req.content.toContentString
    createBodies :+= body
    val o       = JSON.parse(body).asInstanceOf[JSON.JSONObject]
    val catalog = field(o, "catalog_name")
    val full    = s"${catalog}.${field(o, "schema_name")}.${field(o, "name")}"
    if !schemas.getOrElse(catalog, Nil).contains(field(o, "schema_name")) then
      error(HttpStatus.NotFound_404, "SCHEMA_DOES_NOT_EXIST", s"No schema for '${full}'.")
    else if tables.contains(full) then
      error(HttpStatus.Conflict_409, "TABLE_ALREADY_EXISTS", s"Table '${full}' already exists.")
    else
      val info = JSON.JSONObject(o.v :+ ("table_id" -> JSON.JSONString(s"id-${full}")))
      tables += full -> info.toJSON
      json(info.toJSON)

  private def vend(req: Request): Response =
    val body = req.content.toContentString
    vendBodies :+= body
    val o       = JSON.parse(body).asInstanceOf[JSON.JSONObject]
    val tableId = o
      .get("table_id")
      .collect { case JSON.JSONString(s) =>
        s
      }
      .getOrElse("")
    val table = tables.keys.find(n => s"id-${n}" == tableId)
    val write = o.get("operation").contains(JSON.JSONString("READ_WRITE"))
    if denyVending || (write && denyWrites) then
      error(
        HttpStatus.Forbidden_403,
        "PERMISSION_DENIED",
        "Credential vending for external engines is not enabled on this metastore"
      )
    else if table.isEmpty then
      error(HttpStatus.NotFound_404, "TABLE_DOES_NOT_EXIST", s"Table '${tableId}' does not exist.")
    else if vendNothing then
      json(s"""{"expiration_time": ${vendExpiresAt}}""")
    else
      vendedCount += 1
      val n        = vendedCount
      val location = tables(table.get)
      val keys     =
        s""""aws_temp_credentials": {"access_key_id": "ASIAUC${n}", "secret_access_key": "uc-secret-${n}", "session_token": "uc-token-${n}"}"""
      val creds =
        if unknownLocationSettings then
          s""""external_location_settings": {"r2_compatible": {"endpoint": "https://r2.test"}}, ${keys}"""
        else if s3CompatibleKeys.isDefined && location.contains("\"s3://") then
          val settings =
            s""""external_location_settings": {"s3_compatible": {"endpoint": ${q(
                FakeUnityCatalog.S3CompatibleEndpoint
              )}, "region": "us-east-1", "path_style_access": true}}"""
          if s3CompatibleKeys.contains(true) then
            // A static key pair has no session token
            s"""${settings}, "aws_temp_credentials": {"access_key_id": "UCSTATIC${n}", "secret_access_key": "uc-static-${n}", "session_token": null}"""
          else
            s""""aws_temp_credentials": null, ${settings}"""
        else if vendGcsOnly || location.contains("\"gs://") then
          s""""gcp_oauth_token": {"oauth_token": "ya29.vended${n}"}"""
        else if location.contains("\"abfss://") then
          s""""azure_user_delegation_sas": {"sas_token": "sv=2024-05-04&sr=d&sp=rl&sig=vendedsig${n}"}"""
        else
          keys
      json(s"""{${creds}, "expiration_time": ${vendExpiresAt}, "url": "x"}""")
    end if

  end vend

  // --- object stores serving parquet/delta as delta/...

  private def fixtureKeys: Seq[(String, Long)] =
    FileSystem
      .list(deltaRoot, ListOptions.default.withRecursive(true).withIncludeHidden(true))
      .filter(FileSystem.isFile)
      .map(p =>
        s"delta/${p.relativeTo(deltaRoot).segments.mkString("/")}" -> FileSystem.info(p).size
      ) ++ extraObjects.map((k, v) => k -> v.length.toLong)

  /** Keys under `prefix`, and the folders below it with a delimiter */
  private def listing(prefix: String, nested: Boolean): (Seq[(String, Long)], Seq[String]) =
    val keys = fixtureKeys.filter(_._1.startsWith(prefix)).sortBy(_._1)
    if nested then
      val (deeper, direct) = keys.partition(_._1.substring(prefix.length).contains('/'))
      (
        direct,
        deeper.map(k => s"${prefix}${k._1.substring(prefix.length).takeWhile(_ != '/')}/").distinct
      )
    else
      (keys, Seq.empty)

  private def objectResponse(req: Request, key: String, rangeHeader: String): Response =
    val k    = URLEncoder.decode(key)
    val file = deltaRoot.resolve(k.stripPrefix("delta/"))
    val data = extraObjects
      .get(k)
      .orElse(
        Some(file)
          .filter(f => k.startsWith("delta/") && FileSystem.isFile(f))
          .map(FileSystem.readBytes)
      )
    if data.isEmpty then
      Response.notFound
    else
      val bytes = data.get
      req.header(rangeHeader) match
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

  private def s3(req: Request): Response =
    val key =
      if req.uri.startsWith(FakeUnityCatalog.S3CompatibleEndpoint) then
        // Path-style: /{bucket}/{key}
        req
          .path
          .stripPrefix(s"${FakeUnityCatalog.S3CompatibleEndpoint}/")
          .dropWhile(_ != '/')
          .drop(1)
      else
        req.path.substring(req.path.indexOf(".amazonaws.com/") + 15)
    val k = URLEncoder.decode(key)
    if bucketRegion.exists(r => !req.uri.contains(s".s3.${r}.amazonaws.com/")) then
      Response(HttpStatus.MovedPermanently_301).setHeader("x-amz-bucket-region", bucketRegion.get)
    else if req.method.toString == "PUT" && k.startsWith("written/") then
      if req.header("If-None-Match").contains("*") && extraObjects.contains(k) then
        Response(HttpStatus.PreconditionFailed_412)
      else
        extraObjects += k -> req.content.toContentBytes
        Response.ok.setHeader("ETag", "e")
    else if req.method.toString == "DELETE" && k.startsWith("written/") then
      extraObjects -= k
      Response(HttpStatus.NoContent_204)
    else if req.getQueryParam("list-type").isDefined then
      val (files, dirs) = listing(
        req.getQueryParam("prefix").getOrElse(""),
        req.getQueryParam("delimiter").isDefined
      )
      val contents = files.map((k, size) =>
        s"<Contents><Key>${k}</Key><Size>${size}</Size><ETag>e</ETag></Contents>"
      )
      val common = dirs.map(d => s"<CommonPrefixes><Prefix>${d}</Prefix></CommonPrefixes>")
      Response
        .ok
        .withBytesContent(
          s"<ListBucketResult><IsTruncated>false</IsTruncated>${(contents ++ common)
              .mkString}</ListBucketResult>".getBytes("UTF-8")
        )
    else
      objectResponse(req, key, "Range")

  end s3

  private def azure(req: Request): Response =
    val path      = req.path.substring(req.path.indexOf(".blob.core.windows.net/") + 23)
    val container = path.takeWhile(_ != '/')
    val key       = path.drop(container.length + 1)
    if container != "ctr" then
      Response.notFound
    else if req.getQueryParam("comp").contains("list") then
      val (files, dirs) = listing(
        req.getQueryParam("prefix").getOrElse(""),
        req.getQueryParam("delimiter").isDefined
      )
      val blobs = files.map((k, size) =>
        s"<Blob><Name>${k}</Name><Properties><Content-Length>${size}</Content-Length><Etag>0x1</Etag></Properties></Blob>"
      )
      val prefixes = dirs.map(d => s"<BlobPrefix><Name>${d}</Name></BlobPrefix>")
      Response
        .ok
        .withBytesContent(
          s"<EnumerationResults><Blobs>${(blobs ++ prefixes)
              .mkString}</Blobs><NextMarker/></EnumerationResults>".getBytes("UTF-8")
        )
    else
      objectResponse(req, key, "x-ms-range")

end FakeUnityCatalog

object FakeUnityCatalog:
  /** Where the fake's S3-compatible storage answers, path-style */
  val S3CompatibleEndpoint: String = "http://storage.test:9000"
