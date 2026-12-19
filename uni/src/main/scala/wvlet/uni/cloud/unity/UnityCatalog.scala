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

import wvlet.uni.auth.AuthHttp
import wvlet.uni.cloud.AwsCredentials
import wvlet.uni.cloud.CloudErrorCode
import wvlet.uni.cloud.CloudException
import wvlet.uni.cloud.CloudRest
import wvlet.uni.cloud.GoogleAccessToken
import wvlet.uni.cloud.OAuth2ClientCredentials
import wvlet.uni.cloud.iceberg.IcebergRestAuth
import wvlet.uni.cloud.iceberg.IcebergRestCatalog
import wvlet.uni.cloud.iceberg.IcebergRestConfig
import wvlet.uni.cloud.iceberg.IcebergTableId
import wvlet.uni.cloud.parquet.Parquet
import wvlet.uni.cloud.parquet.ParquetDataset
import wvlet.uni.cloud.parquet.ParquetDatasetOptions
import wvlet.uni.cloud.parquet.ParquetTableFormat
import wvlet.uni.cloud.storage.VendedCredentials
import wvlet.uni.cloud.storage.VendedSas
import wvlet.uni.cloud.storage.VendedStorage
import wvlet.uni.cloud.storage.VendedStore
import wvlet.uni.cloud.storage.VendedStoreSettings
import wvlet.uni.http.HttpSyncClient
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.json.JSON.*
import wvlet.uni.util.URLEncoder

/**
  * A read-only client of Unity Catalog's REST API (`/api/2.1/unity-catalog`), for Databricks
  * workspaces and open-source Unity Catalog. It lists catalogs, schemas, and tables, and opens
  * tables with Uni's readers:
  *
  *   - Delta tables through their Delta log, with temporary credentials that Unity Catalog vends
  *   - Iceberg tables, and Delta tables with UniForm Iceberg, through Unity Catalog's Iceberg REST
  *     endpoint ([[icebergCatalog]])
  *   - Parquet tables as the Parquet files under their location
  *
  * The calls are blocking (JVM, Scala Native, and Node.js). A failed call throws a
  * [[CloudException]] with the HTTP status and the server's `error_code` and message;
  * `CloudErrorCode.NotFound` for a missing catalog, schema, or table, `AccessDenied` for 401 and
  * 403.
  */
class UnityCatalog private[uni] (val config: UnityCatalogConfig, clock: () => Long)
    extends AutoCloseable:

  def this(config: UnityCatalogConfig) = this(config, () => System.currentTimeMillis())

  import UnityCatalog.*
  import CloudRest.{arr, exchange, long, parseObject, str}

  require(config.uri.nonEmpty, "Set the Unity Catalog URI with withUri")

  config.auth match
    case _: UnityCatalogAuth.Bearer | _: UnityCatalogAuth.OAuthM2M
        if !AuthHttp.isSecure(config.uri) =>
      throw CloudException(
        CloudErrorCode.InvalidConfig,
        s"A token must not be sent over plain HTTP to ${config.uri} (HTTPS, or HTTP to loopback)"
      )
    case _ =>

  private val api: String = s"${config.uri}${ApiPath}"

  private val oauth: Option[OAuth2ClientCredentials] =
    config.auth match
      case o: UnityCatalogAuth.OAuthM2M =>
        Some(
          OAuth2ClientCredentials(
            tokenUri(o),
            o.clientId,
            o.clientSecret,
            o.scope,
            basicAuth = true,
            config.httpClient,
            clock
          )
        )
      case _ =>
        None

  private var clientOpt: Option[HttpSyncClient]                = None
  private var icebergCatalogs: Map[String, IcebergRestCatalog] = Map.empty
  private var closed                                           = false

  private def client: HttpSyncClient = synchronized {
    if closed then
      throw IllegalStateException("The Unity Catalog client is closed")
    clientOpt.getOrElse {
      val c = config.httpClient.newSyncClient
      clientOpt = Some(c)
      c
    }
  }

  // --- catalogs, schemas, and tables

  def listCatalogs(): Seq[UnityCatalogInfo] =
    paged("list catalogs", s"${api}/catalogs", Seq.empty, "catalogs") { o =>
      UnityCatalogInfo(str(o, "name").getOrElse(""), str(o, "comment"), stringMap(o, "properties"))
    }

  def listSchemas(catalog: String): Seq[UnitySchemaInfo] =
    paged(
      s"list schemas of ${catalog}",
      s"${api}/schemas",
      Seq("catalog_name" -> catalog),
      "schemas"
    ) { o =>
      UnitySchemaInfo(
        str(o, "catalog_name").getOrElse(catalog),
        str(o, "name").getOrElse(""),
        str(o, "comment"),
        stringMap(o, "properties")
      )
    }

  def listTables(catalog: String, schema: String): Seq[UnityTableInfo] =
    paged(
      s"list tables of ${catalog}.${schema}",
      s"${api}/tables",
      Seq("catalog_name" -> catalog, "schema_name" -> schema),
      "tables"
    )(tableInfo)

  /** A table by its full name, `catalog.schema.table` */
  def getTable(fullName: String): UnityTableInfo = tableInfo(
    json(s"get table ${fullName}", send(Request.get(tableUri(fullName))))
  )

  def getTable(catalog: String, schema: String, table: String): UnityTableInfo = getTable(
    s"${catalog}.${schema}.${table}"
  )

  /**
    * Whether the table exists. Uses Databricks' `exists` call; open-source Unity Catalog, which has
    * none, answers through get table.
    */
  def tableExists(fullName: String): Boolean =
    val resp = send(Request.get(s"${tableUri(fullName)}/exists"))
    if resp.isSuccessful then
      parseObject(resp).flatMap(_.get("table_exists")) match
        case Some(JSONBoolean(b)) =>
          b
        case _ =>
          throw CloudException(
            CloudErrorCode.InvalidResponse,
            s"Unity Catalog check of ${fullName}: the response has no table_exists",
            Some(resp.statusCode)
          )
    else if resp.statusCode == 404 || resp.statusCode == 405 || resp.statusCode == 501 then
      try
        getTable(fullName)
        true
      catch
        case e: CloudException if e.code == CloudErrorCode.NotFound =>
          false
    else
      fail(s"check table ${fullName}", resp)

  // --- reading tables

  def dataset(fullName: String): ParquetDataset = dataset(fullName, ParquetDatasetOptions.default)

  /**
    * Opens a table with Uni's readers. Delta and Parquet tables are read with temporary READ
    * credentials from Unity Catalog, through a store the dataset closes when it closes; Iceberg and
    * UniForm tables through [[icebergCatalog]]. `options.version` reads an older Delta version,
    * `options.snapshotId` an older Iceberg snapshot.
    */
  def dataset(fullName: String, options: ParquetDatasetOptions): ParquetDataset = dataset(
    getTable(fullName),
    options
  )

  def dataset(table: UnityTableInfo, options: ParquetDatasetOptions): ParquetDataset =
    val format = table.dataSourceFormat.map(_.toUpperCase)
    format match
      case Some("ICEBERG") =>
        icebergDataset(table, options)
      case Some("DELTA") if table.isUniformIceberg =>
        icebergDataset(table, options)
      case Some("DELTA") =>
        filesDataset(table, options.withTableFormat(ParquetTableFormat.Delta))
      case Some("PARQUET") =>
        filesDataset(table, options.withTableFormat(ParquetTableFormat.Files))
      case Some(other) =>
        throw CloudException(
          CloudErrorCode.Unsupported,
          s"${table.fullName} is a ${other.take(32)} table; Uni reads DELTA, ICEBERG, and PARQUET"
        )
      case None =>
        throw CloudException(
          CloudErrorCode.Unsupported,
          s"${table.fullName} (${table.tableType.getOrElse("no table type")}) has no data source " +
            "format to read; views are not read"
        )
    end match

  end dataset

  /**
    * Unity Catalog's Iceberg REST endpoint for `catalog`, with this client's auth and vended
    * credentials. The client owns it: it is closed with this one.
    */
  def icebergCatalog(catalog: String): IcebergRestCatalog = synchronized {
    if closed then
      throw IllegalStateException("The Unity Catalog client is closed")
    icebergCatalogs.getOrElse(
      catalog, {
        var c = IcebergRestConfig()
          .withUri(s"${api}/${config.icebergPath}")
          .withWarehouse(catalog)
          .withVendedCredentials
          .withHttpClient(config.httpClient)
        config.pageSize.foreach(n => c = c.withPageSize(n))
        config.headers.foreach((k, v) => c = c.withHeader(k, v))
        // Vended keys carry no region; the catalog's own settings override this
        config.s3Region.foreach(r => c = c.withProperty("client.region", r))
        c = c.withAuth(
          config.auth match
            case UnityCatalogAuth.Anonymous =>
              IcebergRestAuth.Anonymous
            case UnityCatalogAuth.Bearer(token) =>
              IcebergRestAuth.Bearer(token)
            case o: UnityCatalogAuth.OAuthM2M =>
              IcebergRestAuth.OAuth2(o.clientId, o.clientSecret, Some(tokenUri(o)), o.scope)
        )
        val ic = IcebergRestCatalog(c, clock, oauth)
        icebergCatalogs += catalog -> ic
        ic
      }
    )
  }

  private def icebergDataset(
      table: UnityTableInfo,
      options: ParquetDatasetOptions
  ): ParquetDataset = icebergCatalog(table.catalogName).dataset(
    IcebergTableId.of(table.schemaName, table.name),
    options.withTableFormat(ParquetTableFormat.Auto)
  )

  private def filesDataset(table: UnityTableInfo, options: ParquetDatasetOptions): ParquetDataset =
    val location = locationOf(table)
    if location.startsWith("file:") then
      // Open-source Unity Catalog keeps local tables under file:/ or file:/// paths
      Parquet.dataset(localPath(location), options)
    else
      storeOf(table) match
        case Some(VendedStore(store, root)) =>
          try
            Parquet.datasetOwningStore(store, root, options)
          catch
            case e: Throwable =>
              store.close()
              throw e
        case None =>
          Parquet.dataset(location, options)

  private def locationOf(table: UnityTableInfo): String = table
    .storageLocation
    .map(_.stripSuffix("/"))
    .getOrElse(
      throw CloudException(
        CloudErrorCode.InvalidResponse,
        s"Unity Catalog returned no storage_location for ${table.fullName}"
      )
    )

  /** A store made from the table's temporary READ credentials; None when none were vended */
  private[unity] def storeOf(table: UnityTableInfo): Option[VendedStore] =
    val id = table
      .tableId
      .getOrElse(
        throw CloudException(
          CloudErrorCode.InvalidResponse,
          s"Unity Catalog returned no table_id for ${table.fullName}"
        )
      )
    VendedStorage.open(
      locationOf(table),
      VendedStoreSettings(s3Region = config.s3Region),
      temporaryCredentials(id, table.fullName),
      () => temporaryCredentials(id, table.fullName),
      config.httpClient,
      clock,
      Source,
      "unity-catalog-vended"
    )

  /** `POST /temporary-table-credentials` for reading */
  private def temporaryCredentials(tableId: String, fullName: String): VendedCredentials =
    val body = JSONObject(Seq("table_id" -> JSONString(tableId), "operation" -> JSONString("READ")))
    val o    = json(
      s"get temporary credentials for ${fullName}",
      send(Request.post(s"${api}/temporary-table-credentials").withJsonContent(body.toJSON))
    )
    val expires = long(o, "expiration_time")
    VendedCredentials(
      aws = obj(o, "aws_temp_credentials").flatMap { a =>
        for
          id     <- str(a, "access_key_id").filter(_.nonEmpty)
          secret <- str(a, "secret_access_key").filter(_.nonEmpty)
        yield AwsCredentials(id, secret, str(a, "session_token").filter(_.nonEmpty), expires)
      },
      gcs = obj(o, "gcp_oauth_token")
        .flatMap(str(_, "oauth_token"))
        .filter(_.nonEmpty)
        .map(GoogleAccessToken(_, expires)),
      azureSas = obj(o, "azure_user_delegation_sas")
        .flatMap(str(_, "sas_token"))
        .filter(_.nonEmpty)
        .map(VendedSas(_, expires))
    )

  def close(): Unit =
    val iceberg = synchronized {
      closed = true
      val cs = icebergCatalogs.values.toSeq
      icebergCatalogs = Map.empty
      clientOpt.foreach(_.close())
      clientOpt = None
      cs
    }
    iceberg.foreach(_.close())
    oauth.foreach(_.close())

  override def toString: String = s"UnityCatalog(${config})"

  // --- requests

  private def tokenUri(o: UnityCatalogAuth.OAuthM2M): String = o
    .tokenUri
    .getOrElse(s"${config.uri}/oidc/v1/token")

  private def tableUri(fullName: String): String = s"${api}/tables/${URLEncoder.encode(fullName)}"

  private def paged[A](op: String, uri: String, query: Seq[(String, String)], key: String)(
      item: JSONObject => A
  ): Seq[A] =
    val out                                                  = Seq.newBuilder[A]
    def loop(token: Option[String], seen: Set[String]): Unit =
      val q =
        query ++ config.pageSize.map("max_results" -> _.toString) ++ token.map("page_token" -> _)
      val o = json(op, send(Request.get(CloudRest.withQuery(uri, q))))
      out ++=
        arr(o, key).collect { case x: JSONObject =>
          item(x)
        }
      str(o, "next_page_token").filter(_.nonEmpty) match
        case Some(next) if seen.contains(next) =>
          throw CloudException(
            CloudErrorCode.InvalidResponse,
            s"Unity Catalog repeated a page token while trying to ${op}"
          )
        case Some(next) =>
          loop(Some(next), seen + next)
        case None =>
    loop(None, Set.empty)
    out.result()

  /** Sends a request with auth and headers; with OAuth M2M, a 401 gets a new token once */
  private def send(req: Request): Response =
    val base =
      config
        .headers
        .foldLeft(req.setHeader("Accept", "application/json"))((r, kv) => r.setHeader(kv._1, kv._2))
    // The client first: a closed catalog must not fetch a token
    val c    = client
    val sent = authorize(base)
    val resp = exchange(c, sent)
    oauth match
      case Some(o) if resp.statusCode == 401 =>
        o.invalidate(sent.header("Authorization"))
        exchange(c, authorize(base))
      case _ =>
        resp

  private def authorize(req: Request): Request =
    config.auth match
      case UnityCatalogAuth.Anonymous =>
        req
      case UnityCatalogAuth.Bearer(token) =>
        req.withBearerToken(token)
      case _: UnityCatalogAuth.OAuthM2M =>
        req.withBearerToken(oauth.get.token)

  // --- responses

  private def json(op: String, resp: Response): JSONObject =
    if !resp.isSuccessful then
      fail(op, resp)
    parseObject(resp).getOrElse(
      throw CloudException(
        CloudErrorCode.InvalidResponse,
        s"Unity Catalog ${op}: the response is not a JSON object",
        Some(resp.statusCode)
      )
    )

  private def fail(op: String, resp: Response): Nothing =
    val body      = parseObject(resp)
    val errorCode = body.flatMap(str(_, "error_code")).flatMap(CloudRest.identifier)
    val msg       = body.flatMap(str(_, "message")).map(CloudRest.short).filter(_.nonEmpty)
    val code      =
      (resp.statusCode, errorCode) match
        case (404, _) =>
          CloudErrorCode.NotFound
        case (_, Some(c)) if c == "NOT_FOUND" || c.endsWith("_DOES_NOT_EXIST") =>
          CloudErrorCode.NotFound
        case (401 | 403, _) =>
          CloudErrorCode.AccessDenied
        case (_, Some("PERMISSION_DENIED" | "UNAUTHENTICATED")) =>
          CloudErrorCode.AccessDenied
        case _ =>
          CloudErrorCode.InvalidResponse
    throw CloudException(
      code,
      s"Unity Catalog ${op} failed: HTTP ${resp.statusCode}${errorCode
          .map(c => s" ${c}")
          .getOrElse("")}${msg.map(m => s": ${m}").getOrElse("")}",
      Some(resp.statusCode)
    )

end UnityCatalog

object UnityCatalog:
  /** The REST API's path under the server URI */
  val ApiPath: String = "/api/2.1/unity-catalog"

  private val Source: String = "Unity Catalog"

  private def obj(o: JSONObject, key: String): Option[JSONObject] = o
    .get(key)
    .collect { case x: JSONObject =>
      x
    }

  private def stringMap(o: JSONObject, key: String): Map[String, String] = obj(o, key)
    .map(CloudRest.stringMap)
    .getOrElse(Map.empty)

  /** `file:/a`, `file:///a` → `/a` */
  private def localPath(location: String): String =
    val p = location.stripPrefix("file:")
    if p.startsWith("///") then
      p.substring(2)
    else
      p

  private def tableInfo(o: JSONObject): UnityTableInfo =
    import CloudRest.{arr, long, str}
    UnityTableInfo(
      catalogName = str(o, "catalog_name").getOrElse(""),
      schemaName = str(o, "schema_name").getOrElse(""),
      name = str(o, "name").getOrElse(""),
      tableId = str(o, "table_id"),
      tableType = str(o, "table_type"),
      dataSourceFormat = str(o, "data_source_format"),
      storageLocation = str(o, "storage_location").filter(_.nonEmpty),
      columns = arr(o, "columns").collect { case c: JSONObject =>
        UnityColumn(
          name = str(c, "name").getOrElse(""),
          typeText = str(c, "type_text").getOrElse(""),
          typeName = str(c, "type_name").getOrElse(""),
          position = long(c, "position").map(_.toInt).getOrElse(0),
          nullable =
            c.get("nullable") match
              case Some(JSONBoolean(b)) =>
                b
              case _ =>
                true
          ,
          partitionIndex = long(c, "partition_index").map(_.toInt),
          comment = str(c, "comment")
        )
      },
      properties = stringMap(o, "properties"),
      comment = str(o, "comment")
    )

  end tableInfo

end UnityCatalog
