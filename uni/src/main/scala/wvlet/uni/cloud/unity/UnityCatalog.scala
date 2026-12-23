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
import wvlet.uni.cloud.parquet.DatasetTarget
import wvlet.uni.cloud.parquet.DatasetWriterCore
import wvlet.uni.cloud.parquet.Parquet
import wvlet.uni.cloud.parquet.ParquetDataset
import wvlet.uni.cloud.parquet.ParquetDatasetBatchWriter
import wvlet.uni.cloud.parquet.ParquetDatasetOptions
import wvlet.uni.cloud.parquet.ParquetDatasetRecordWriter
import wvlet.uni.cloud.parquet.ParquetDatasetWriteOptions
import wvlet.uni.cloud.parquet.ParquetDatasetWriter
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetTableFormat
import wvlet.uni.cloud.parquet.WrittenFile
import wvlet.uni.cloud.storage.VendedCredentials
import wvlet.uni.cloud.storage.VendedSas
import wvlet.uni.cloud.storage.VendedStorage
import wvlet.uni.cloud.storage.VendedStore
import wvlet.uni.cloud.storage.VendedStoreSettings
import wvlet.uni.http.HttpSyncClient
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON.*
import wvlet.uni.surface.Surface
import wvlet.uni.util.URLEncoder
import wvlet.uni.weaver.Weaver

/**
  * A client of Unity Catalog's REST API (`/api/2.1/unity-catalog`), for Databricks workspaces and
  * open-source Unity Catalog. It lists catalogs, schemas, and tables, and opens tables with Uni's
  * readers:
  *
  *   - Delta tables through their Delta log, with temporary credentials that Unity Catalog vends
  *   - Iceberg tables, and Delta tables with UniForm Iceberg, through Unity Catalog's Iceberg REST
  *     endpoint ([[icebergCatalog]])
  *   - Parquet tables as the Parquet files under their location
  *
  * It creates and drops schemas and external tables, and writes Iceberg tables (through
  * [[icebergCatalog]]) and external Delta and Parquet tables, with storage credentials that Unity
  * Catalog vends for writing. Managed and UniForm Delta tables are not written.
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
    * UniForm tables through [[icebergCatalog]]. `options.version` reads an older Delta version, and
    * `options.snapshotId`, `snapshotAsOf`, or `snapshotRef` another Iceberg snapshot.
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
          .withVendedWritesOnly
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

  /**
    * A store made from the table's temporary credentials for `operation` (`READ` or `READ_WRITE`);
    * None when none were vended
    */
  private[unity] def storeOf(
      table: UnityTableInfo,
      operation: String = "READ"
  ): Option[VendedStore] =
    val id = table
      .tableId
      .getOrElse(
        throw CloudException(
          CloudErrorCode.InvalidResponse,
          s"Unity Catalog returned no table_id for ${table.fullName}"
        )
      )
    val location = locationOf(table)
    val vend     = temporaryCredentials(id, table.fullName, operation)
    val initial  = vend.credentials
    // The catalog chose this endpoint, so only the keys it vended may be signed for it
    vend
      .s3Compatible
      .foreach { c =>
        if initial.aws.isEmpty then
          throw CloudException(
            CloudErrorCode.NoCredentials,
            s"Unity Catalog vended the S3-compatible endpoint ${c.endpoint} for ${table
                .fullName} but no keys; Uni doesn't sign other credentials for it. Set server.s3-compatible-storage.static-key-vending=static-key, or a role_arn on the storage credential"
          )
      }
    // With withS3Region, open makes a store even without keys, which would sign with the user's own
    val vendedForScheme =
      VendedStorage.schemeOf(location) match
        case "s3" | "s3a" | "s3n" =>
          initial.aws.isDefined
        case "gs" =>
          initial.gcs.isDefined
        case "abfss" | "abfs" | "wasbs" | "wasb" =>
          initial.azureSas.isDefined
        case _ =>
          !initial.isEmpty
    if operation == "READ_WRITE" && !vendedForScheme then
      throw CloudException(
        CloudErrorCode.NoCredentials,
        s"Unity Catalog vended no storage credentials to write ${table.fullName}"
      )
    val settings =
      vend
        .s3Compatible
        .fold(VendedStoreSettings(s3Region = config.s3Region)) { c =>
          VendedStoreSettings(
            s3Region = c.region.orElse(config.s3Region),
            s3Endpoint = Some(c.endpoint),
            s3PathStyle = Some(c.pathStyle),
            s3ConditionalWrites = config.s3ConditionalWrites
          )
        }
    VendedStorage.open(
      location,
      settings,
      initial,
      () => temporaryCredentials(id, table.fullName, operation).credentials,
      config.httpClient,
      clock,
      Source,
      "unity-catalog-vended"
    )

  end storeOf

  /** `POST /temporary-table-credentials` for `operation` (`READ` or `READ_WRITE`) */
  private def temporaryCredentials(tableId: String, fullName: String, operation: String): Vend =
    val body = JSONObject(
      Seq("table_id" -> JSONString(tableId), "operation" -> JSONString(operation))
    )
    val resp = send(
      Request.post(s"${api}/temporary-table-credentials").withJsonContent(body.toJSON)
    )
    if operation == "READ_WRITE" && (resp.statusCode == 401 || resp.statusCode == 403) then
      fail(
        s"get write credentials for ${fullName} (check MODIFY on the table, and EXTERNAL USE SCHEMA on Databricks)",
        resp
      )
    val o           = json(s"get temporary credentials for ${fullName}", resp)
    val expires     = long(o, "expiration_time")
    val credentials = VendedCredentials(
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
    Vend(credentials, s3CompatibleOf(o, fullName))

  end temporaryCredentials

  /**
    * `external_location_settings.s3_compatible`: where vended keys for S3-compatible storage go.
    * The spec forbids using the keys without it, so settings Uni can't read refuse the credentials.
    */
  private def s3CompatibleOf(o: JSONObject, fullName: String): Option[S3Compatible] = obj(
    o,
    "external_location_settings"
  ).flatMap { settings =>
    def unreadable: Nothing =
      throw CloudException(
        CloudErrorCode.Unsupported,
        s"Unity Catalog sent storage settings for ${fullName} that Uni doesn't read (${settings
            .v
            .collect {
              case (k, v) if !v.isInstanceOf[JSONNull] =>
                k.take(64)
            }
            .mkString(", ")})"
      )
    obj(settings, "s3_compatible") match
      case Some(c) =>
        val endpoint  = str(c, "endpoint").filter(_.nonEmpty).getOrElse(unreadable)
        val pathStyle =
          c.get("path_style_access") match
            case Some(JSONBoolean(b)) =>
              b
            case _ =>
              false
        Some(S3Compatible(endpoint, str(c, "region").filter(_.nonEmpty), pathStyle))
      case None if settings.v.forall(_._2.isInstanceOf[JSONNull]) =>
        None
      case None =>
        unreadable
  }

  // --- creating and dropping schemas and tables

  /** Creates a schema in `catalog`; fails when it exists */
  def createSchema(
      catalog: String,
      schema: String,
      comment: Option[String] = None,
      properties: Map[String, String] = Map.empty
  ): UnitySchemaInfo =
    val body = JSONObject(
      Seq("name" -> JSONString(schema), "catalog_name" -> JSONString(catalog)) ++
        comment.map(c => "comment" -> JSONString(c)) ++
        Seq("properties" -> stringObject(properties))
    )
    schemaInfo(
      json(
        s"create schema ${catalog}.${schema}",
        send(Request.post(s"${api}/schemas").withJsonContent(body.toJSON))
      )
    )

  /**
    * Drops a schema. Unity Catalog refuses a schema that still has tables unless `force` is set,
    * which drops them too.
    */
  def dropSchema(catalog: String, schema: String, force: Boolean = false): Unit =
    val uri  = s"${api}/schemas/${URLEncoder.encode(s"${catalog}.${schema}")}"
    val resp = send(
      Request.delete(
        if force then
          s"${uri}?force=true"
        else
          uri
      )
    )
    if !resp.isSuccessful then
      fail(s"drop schema ${catalog}.${schema}", resp)

  /**
    * Registers an external table at `location` with the columns of `schema`. `format` is the data
    * source format, such as `PARQUET` or `DELTA`. `partitionBy` names the partition columns in
    * order. Uni writes PARQUET and DELTA tables (see [[newDatasetWriter]]): the first write to an
    * empty DELTA location creates its log from these columns; managed Iceberg tables are created by
    * writing to a missing name with `ParquetTableFormat.Iceberg`, or with
    * `icebergCatalog(catalog).createTable`.
    */
  def createTable(
      fullName: String,
      schema: ParquetSchema,
      format: String,
      location: String,
      partitionBy: Seq[String] = Seq.empty,
      properties: Map[String, String] = Map.empty,
      comment: Option[String] = None
  ): UnityTableInfo =
    val (catalog, schemaName, name) = splitName(fullName)
    val body                        = JSONObject(
      Seq(
        "name"               -> JSONString(name),
        "catalog_name"       -> JSONString(catalog),
        "schema_name"        -> JSONString(schemaName),
        "table_type"         -> JSONString("EXTERNAL"),
        "data_source_format" -> JSONString(format.toUpperCase),
        "storage_location"   -> JSONString(location.stripSuffix("/")),
        "columns"    -> JSONArray(UnityColumnTypes.columns(schema, partitionBy).toIndexedSeq),
        "properties" -> stringObject(properties)
      ) ++ comment.map(c => "comment" -> JSONString(c))
    )
    tableInfo(
      json(
        s"create table ${fullName}",
        send(Request.post(s"${api}/tables").withJsonContent(body.toJSON))
      )
    )

  /**
    * Drops a table. An external table's files stay where they are. Unity Catalog deletes a managed
    * table's data with it, so a managed table is dropped only with `purge = true`.
    */
  def dropTable(fullName: String, purge: Boolean = false): Unit =
    val table = getTable(fullName)
    if table.tableType.exists(_.equalsIgnoreCase("MANAGED")) && !purge then
      throw CloudException(
        CloudErrorCode.InvalidConfig,
        s"${table
            .fullName} is a managed table: dropping it deletes its data. Pass purge = true to drop it"
      )
    val resp = send(Request.delete(tableUri(table.fullName)))
    if !resp.isSuccessful then
      fail(s"drop table ${table.fullName}", resp)

  // --- writing tables

  /**
    * A dataset writer of case classes to a table, as [[Parquet.newDatasetWriter]] writes to a path;
    * `options` sets the mode (append, overwrite) and file sizes. Closing the writer commits.
    *
    *   - An Iceberg table is written through [[icebergCatalog]], atomically. When the table doesn't
    *     exist and `options` asks for `ParquetTableFormat.Iceberg`, the write creates it with the
    *     schema of `A` (create table as select), as a managed table on Databricks.
    *   - An external Delta table gets data files and one commit to its Delta log, after a check
    *     that `A` matches its columns. The first write to an empty location creates the log. Tables
    *     whose Delta features Uni doesn't support fail before any file is written.
    *   - An external Parquet table gets plain files under its location, after a check that `A`
    *     matches its columns. An overwrite deletes the old files, so readers may see a partial
    *     table until it finishes.
    *
    * Storage is written only with credentials that Unity Catalog vends for writing; a table that
    * vends none is refused. Managed Delta tables, UniForm tables, and other formats are refused
    * before anything is written.
    */
  inline def newDatasetWriter[A](
      fullName: String,
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  )(using weaver: Weaver[A]): ParquetDatasetWriter[A] =
    val schema       = ParquetSchema.fromSurface(Surface.of[A], options.writeOptions)
    val (target, op) = writeTarget(fullName, schema, options)
    ParquetDatasetWriter.create(target, schema, op, weaver)

  /** Writes rows to a table and commits them, as [[newDatasetWriter]] does */
  inline def writeDataset[A](
      fullName: String,
      rows: IterableOnce[A],
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  )(using weaver: Weaver[A]): Seq[WrittenFile] = Parquet.writeAllTo(
    newDatasetWriter[A](fullName, options),
    rows
  )

  /** A writer of records (maps, JSON, or value sequences) to a table, with `schema` */
  def newDatasetRecordWriter(
      fullName: String,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  ): ParquetDatasetRecordWriter =
    val (target, op) = writeTarget(fullName, schema, options)
    ParquetDatasetRecordWriter(DatasetWriterCore.create(target, schema, op))

  /** A writer of column batches to a table, with `schema` */
  def newDatasetBatchWriter(
      fullName: String,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  ): ParquetDatasetBatchWriter =
    val (target, op) = writeTarget(fullName, schema, options)
    ParquetDatasetBatchWriter(DatasetWriterCore.create(target, schema, op))

  /** Where a write goes, and its options, by the table's format */
  private[unity] def writeTarget(
      fullName: String,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions
  ): (DatasetTarget, ParquetDatasetWriteOptions) =
    val existing =
      try
        Some(getTable(fullName))
      catch
        case e: CloudException if e.code == CloudErrorCode.NotFound =>
          None
    existing match
      case None if options.tableFormat == ParquetTableFormat.Iceberg =>
        val (catalog, schemaName, name) = splitName(fullName)
        icebergTarget(catalog, IcebergTableId.of(schemaName, name), schema, options)
      case None =>
        throw CloudException(
          CloudErrorCode.NotFound,
          s"${fullName} does not exist. Write with ParquetTableFormat.Iceberg to create a " +
            "managed Iceberg table, or register an external table with createTable first"
        )
      case Some(table) =>
        writeTargetOf(table, schema, options)

  private def writeTargetOf(
      table: UnityTableInfo,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions
  ): (DatasetTarget, ParquetDatasetWriteOptions) =
    def refuse(msg: String): Nothing = throw CloudException(CloudErrorCode.Unsupported, msg)
    def requireFormat(allowed: ParquetTableFormat, name: String): Unit =
      if options.tableFormat != ParquetTableFormat.Auto && options.tableFormat != allowed then
        refuse(
          s"${table.fullName} is a ${name} table, but the write asks for ${options.tableFormat}"
        )
    val managed = table.tableType.exists(_.equalsIgnoreCase("MANAGED"))
    table.dataSourceFormat.map(_.toUpperCase) match
      case Some("ICEBERG") =>
        requireFormat(ParquetTableFormat.Iceberg, "ICEBERG")
        icebergTarget(
          table.catalogName,
          IcebergTableId.of(table.schemaName, table.name),
          schema,
          options
        )
      case Some("DELTA") if table.isUniformIceberg =>
        refuse(
          s"${table.fullName} is a Delta table with UniForm Iceberg, which Unity Catalog serves " +
            "read-only through Iceberg REST; write it with a Delta engine"
        )
      case Some("DELTA") if managed =>
        refuse(
          s"${table.fullName} is a managed Delta table, which external engines write through " +
            "catalog-managed commits; Uni doesn't. Write a managed Iceberg table instead"
        )
      case Some("DELTA") =>
        requireFormat(ParquetTableFormat.Delta, "DELTA")
        filesWrite(table, schema, options, ParquetTableFormat.Delta)
      case Some("PARQUET") =>
        requireFormat(ParquetTableFormat.Files, "PARQUET")
        filesWrite(table, schema, options, ParquetTableFormat.Files)
      case Some(other) =>
        refuse(
          s"${table.fullName} is a ${other.take(
              32
            )} table; Uni writes ICEBERG, DELTA, and PARQUET tables"
        )
      case None =>
        refuse(
          s"${table.fullName} (${table.tableType.getOrElse("no table type")}) has no data " +
            "source format to write; views are not written"
        )
    end match

  end writeTargetOf

  /**
    * An external table written under its location: the rows must match its columns, and its Unity
    * Catalog partition columns are the write's
    */
  private def filesWrite(
      table: UnityTableInfo,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions,
      format: ParquetTableFormat
  ): (DatasetTarget, ParquetDatasetWriteOptions) =
    UnityColumnTypes.checkColumns(table, schema)
    val partitions = table
      .columns
      .filter(_.partitionIndex.isDefined)
      .sortBy(_.partitionIndex)
      .map(c => schema.fields.find(_.name.equalsIgnoreCase(c.name)).fold(c.name)(_.name))
    if options.partitionBy.nonEmpty && options.partitionBy != partitions then
      throw CloudException(
        CloudErrorCode.InvalidConfig,
        s"${table.fullName} is partitioned by (${partitions.mkString(", ")}), but the write " +
          s"asks for (${options.partitionBy.mkString(", ")})"
      )
    val target = filesTarget(table)
    if format == ParquetTableFormat.Delta then
      try
        DatasetWriterCore.checkConditionalWrites(target)
      catch
        case e: ParquetException =>
          target.closeStore()
          throw CloudException(
            CloudErrorCode.Unsupported,
            s"Uni commits to the Delta table ${table
                .fullName} by creating a log file only if it is absent, which the S3-compatible storage that Unity Catalog vended may not enforce. If it honors If-None-Match, set UnityCatalogConfig.withS3ConditionalWrites(true)",
            cause = e
          )
    (target, options.withTableFormat(format).withPartitionBy(partitions*))

  end filesWrite

  private def icebergTarget(
      catalog: String,
      id: IcebergTableId,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions
  ): (DatasetTarget, ParquetDatasetWriteOptions) =
    val ic   = icebergCatalog(catalog)
    val opts = ic.tableOptions(options)
    (ic.writeTarget(id, schema, opts), opts)

  /** The table's location, through a store of temporary READ_WRITE credentials */
  private def filesTarget(table: UnityTableInfo): DatasetTarget =
    val location = locationOf(table)
    if location.startsWith("file:") then
      DatasetTarget.Local(IOPath.parse(localPath(location)))
    else
      storeOf(table, "READ_WRITE") match
        case Some(VendedStore(store, root)) =>
          DatasetTarget.Objects(store, ParquetDataset.objectRoot(root), ownsStore = true)
        case None =>
          throw CloudException(
            CloudErrorCode.NoCredentials,
            s"Unity Catalog vended no storage credentials to write ${table.fullName}"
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

  /**
    * A temporary-credentials response: the credentials and, for S3-compatible storage, where to go
    */
  private case class Vend(credentials: VendedCredentials, s3Compatible: Option[S3Compatible])

  private case class S3Compatible(endpoint: String, region: Option[String], pathStyle: Boolean)

  private def obj(o: JSONObject, key: String): Option[JSONObject] = o
    .get(key)
    .collect { case x: JSONObject =>
      x
    }

  private def stringObject(m: Map[String, String]): JSONObject = JSONObject(
    m.toSeq.sortBy(_._1).map((k, v) => k -> JSONString(v))
  )

  /** `catalog.schema.table` → its three parts */
  private def splitName(fullName: String): (String, String, String) =
    fullName.split("\\.", -1) match
      case Array(c, s, t) if c.nonEmpty && s.nonEmpty && t.nonEmpty =>
        (c, s, t)
      case _ =>
        throw IllegalArgumentException(
          s"Give the table as catalog.schema.table: ${fullName.take(256)}"
        )

  private def schemaInfo(o: JSONObject): UnitySchemaInfo =
    import CloudRest.str
    UnitySchemaInfo(
      catalogName = str(o, "catalog_name").getOrElse(""),
      name = str(o, "name").getOrElse(""),
      comment = str(o, "comment"),
      properties = stringMap(o, "properties")
    )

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
