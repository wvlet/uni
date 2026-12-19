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

import wvlet.uni.auth.AuthHttp
import wvlet.uni.cloud.AwsCredentials
import wvlet.uni.cloud.CloudErrorCode
import wvlet.uni.cloud.CloudException
import wvlet.uni.cloud.SigV4
import wvlet.uni.cloud.SigV4Request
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
import wvlet.uni.cloud.parquet.ParquetFilter
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetTableFormat
import wvlet.uni.cloud.parquet.WrittenFile
import wvlet.uni.cloud.storage.ObjectStore
import wvlet.uni.cloud.storage.ObjectUri
import wvlet.uni.http.HttpContent
import wvlet.uni.http.HttpException
import wvlet.uni.http.HttpMaxRetryException
import wvlet.uni.http.HttpSyncClient
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.surface.Surface
import wvlet.uni.util.Sha256
import wvlet.uni.util.URLEncoder
import wvlet.uni.weaver.Weaver

import scala.util.control.NonFatal

/**
  * A client of an Apache Iceberg REST catalog: AWS Glue, S3 Tables, Apache Polaris (Snowflake Open
  * Catalog), Unity Catalog's Iceberg endpoint, Lakekeeper, Nessie, Cloudflare R2, and others that
  * follow the REST catalog spec. It lists namespaces and tables, loads tables, and opens them with
  * Uni's Iceberg reader, so deletes, pruning, and time travel work as for a path.
  *
  * It also writes: it creates and drops namespaces and tables, and appends, overwrites, deletes and
  * updates rows, changes schemas, compacts, and expires snapshots with Uni's Iceberg writer. The
  * writer puts data and manifest files under the table's location (with vended credentials when the
  * catalog sends them) and commits each change through the catalog, which checks that the table
  * hasn't changed underneath. When another writer commits first (HTTP 409), the change is rebased
  * or planned again, as for a path.
  *
  * The calls are blocking (JVM, Scala Native, and Node.js). A failed call throws a
  * [[CloudException]] with the HTTP status and the catalog's error type and message;
  * `CloudErrorCode.NotFound` for a missing namespace or table, `AccessDenied` for 401 and 403.
  */
class IcebergRestCatalog private[uni] (val config: IcebergRestConfig, clock: () => Long)
    extends AutoCloseable:

  def this(config: IcebergRestConfig) = this(config, () => System.currentTimeMillis())

  import IcebergRestCatalog.*

  require(config.uri.nonEmpty, "Set the catalog URI with withUri")

  checkSecure(config.uri)

  /** Tokens go only over HTTPS, or HTTP to loopback; also for a `uri` the server overrides */
  private def checkSecure(uri: String): String =
    config.auth match
      case _: IcebergRestAuth.Bearer | _: IcebergRestAuth.OAuth2 if !AuthHttp.isSecure(uri) =>
        throw CloudException(
          CloudErrorCode.InvalidConfig,
          s"A token must not be sent over plain HTTP to ${uri} (HTTPS, or HTTP to loopback)"
        )
      case _ =>
        uri

  private var clientOpt: Option[HttpSyncClient]      = None
  private var writeClientOpt: Option[HttpSyncClient] = None
  private var tokenClientOpt: Option[HttpSyncClient] = None

  private var closed = false

  private def client: HttpSyncClient = synchronized {
    if closed then
      throw IllegalStateException("The Iceberg REST catalog is closed")
    clientOpt.getOrElse {
      val c = config.httpClient.newSyncClient
      clientOpt = Some(c)
      c
    }
  }

  /**
    * The client for requests that change the catalog: never retried, since a retried commit that
    * already landed would fail its requirements and look like another writer's
    */
  private def writeClient: HttpSyncClient = synchronized {
    if closed then
      throw IllegalStateException("The Iceberg REST catalog is closed")
    writeClientOpt.getOrElse {
      val c = config.httpClient.noRetry.newSyncClient
      writeClientOpt = Some(c)
      c
    }
  }

  private def tokenClient: HttpSyncClient = synchronized {
    tokenClientOpt.getOrElse {
      val c =
        config
          .httpClient
          .noRetry
          .noFollowRedirects
          .withMaxResponseBytes(AuthHttp.MaxBodyBytes)
          .newSyncClient
      tokenClientOpt = Some(c)
      c
    }
  }

  private var resolvedOpt: Option[Resolved]               = None
  private var cachedToken: Option[(String, Option[Long])] = None

  /** The catalog properties: server defaults, then the client's, then server overrides */
  def properties: Map[String, String] = resolved.properties

  /** The namespaces directly under `parent` (the top level by default), across all pages */
  def listNamespaces(parent: IcebergNamespace = IcebergNamespace.root): Seq[IcebergNamespace] =
    val r     = resolved
    val query = Option.when(!parent.isRoot)("parent" -> parent.levels.mkString(r.separator))
    paged(s"list namespaces under ${parent}", path(r, "namespaces"), query.toSeq) { o =>
      arr(o, "namespaces").collect { case JSONArray(levels) =>
        IcebergNamespace(
          levels.collect { case JSONString(s) =>
            s
          }
        )
      }
    }

  /** The tables in `namespace`, across all pages */
  def listTables(namespace: IcebergNamespace): Seq[IcebergTableId] =
    val r = resolved
    paged(s"list tables in ${namespace}", path(r, "namespaces", ns(r, namespace), "tables"), Nil) {
      o =>
        arr(o, "identifiers").collect { case id: JSONObject =>
          IcebergTableId(
            IcebergNamespace(
              arr(id, "namespace").collect { case JSONString(s) =>
                s
              }
            ),
            str(id, "name").getOrElse("")
          )
        }
    }

  /** True when the table exists (`HEAD` on the table) */
  def tableExists(id: IcebergTableId): Boolean =
    val resp = send(Request.head(tableUri(resolved, id)))
    if resp.isSuccessful then
      true
    else if resp.statusCode == 404 then
      false
    else
      fail(s"check table ${id}", resp)

  /** Loads a table: its metadata location, metadata, and vended settings */
  def loadTable(id: IcebergTableId): IcebergLoadedTable =
    val req = withDelegation(Request.get(tableUri(resolved, id)))
    loadedTable(id, json(s"load table ${id}", send(req)))

  /** A `LoadTableResult` */
  private def loadedTable(id: IcebergTableId, o: JSONObject): IcebergLoadedTable =
    val meta =
      o.get("metadata") match
        case Some(m: JSONObject) =>
          m
        case _ =>
          JSONObject(Seq.empty)
    IcebergLoadedTable(
      id,
      str(o, "metadata-location"),
      meta,
      stringMap(o, "config"),
      storageCredentials(o)
    )

  /**
    * Fresh vended storage credentials of a table: from the spec's credentials endpoint when the
    * catalog advertises it, else by loading the table again (its `config` comes back as a
    * credential for every path, prefix "")
    */
  def loadCredentials(id: IcebergTableId): Seq[IcebergStorageCredential] =
    val r = resolved
    if r.endpoints.contains(CredentialsEndpoint) then
      val req = withDelegation(Request.get(s"${tableUri(r, id)}/credentials"))
      storageCredentials(json(s"load credentials of ${id}", send(req)))
    else
      val t = loadTable(id)
      IcebergStorageCredential("", t.config) +: t.storageCredentials

  /** A dataset of the table's current snapshot (or `options.snapshotId`) */
  def dataset(id: IcebergTableId): ParquetDataset = dataset(id, ParquetDatasetOptions.default)

  /**
    * Opens a table with Uni's Iceberg reader. With vended credentials (or catalog storage settings
    * such as `s3.endpoint`), the dataset reads through a store made from them and closes it when it
    * closes; otherwise the default store for the location's scheme is used.
    */
  def dataset(id: IcebergTableId, options: ParquetDatasetOptions): ParquetDataset =
    val table = loadTable(id)
    val loc   = metadataLocation(table)
    objectStore(table) match
      case Some(store) =>
        try
          Parquet.datasetOwningStore(store, loc, options)
        catch
          case e: Throwable =>
            store.close()
            throw e
      case None =>
        Parquet.dataset(loc, options)

  /** Opens a table through `store`, which the dataset leaves open */
  def dataset(
      store: ObjectStore,
      id: IcebergTableId,
      options: ParquetDatasetOptions = ParquetDatasetOptions.default
  ): ParquetDataset = Parquet.dataset(store, metadataLocation(loadTable(id)), options)

  /**
    * A store for the table's files made from the settings the catalog sent: vended S3 keys (with
    * `s3.region`, `s3.endpoint`, `s3.path-style-access`) or a GCS `gcs.oauth2.token`. Vended
    * credentials are fetched again shortly before they expire. None when the catalog sent nothing
    * usable for the location's scheme. The caller closes the store.
    */
  def objectStore(table: IcebergLoadedTable): Option[ObjectStore] = storeAt(
    table,
    metadataLocation(table)
  )

  private def storeAt(table: IcebergLoadedTable, loc: String): Option[ObjectStore] =
    IcebergRestStorage.storeFor(
      loc,
      properties ++ table.storageConfigFor(loc),
      config.httpClient,
      clock,
      // Only the fresh credentials: falling back to the table's old config would reuse expired keys
      () =>
        properties ++
          table
            .copy(config = Map.empty, storageCredentials = loadCredentials(table.id))
            .storageConfigFor(loc)
    )

  // --- namespaces and tables

  /** Creates a namespace with optional properties; fails when it exists */
  def createNamespace(
      namespace: IcebergNamespace,
      properties: Map[String, String] = Map.empty
  ): Unit =
    require(!namespace.isRoot, "Give the namespace to create")
    val body = JSONObject(
      Seq(
        "namespace"  -> JSONArray(namespace.levels.map(JSONString(_)).toIndexedSeq),
        "properties" -> stringObject(properties)
      )
    )
    val r = resolved
    json(s"create namespace ${namespace}", sendWrite(postJson(path(r, "namespaces"), body)))

  /** Drops an empty namespace */
  def dropNamespace(namespace: IcebergNamespace): Unit =
    require(!namespace.isRoot, "Give the namespace to drop")
    val r = resolved
    expectSuccess(
      s"drop namespace ${namespace}",
      sendWrite(Request.delete(path(r, "namespaces", ns(r, namespace))))
    )

  /**
    * Creates an empty table with `schema`, partitioned and with properties as `options` says
    * (`withPartitionBy`, `withBucketBy`, `withTableProperties`, where `format-version` picks the
    * format version). The catalog picks the location unless `location` is given. Field IDs are
    * assigned as for a table Uni creates; the catalog may assign its own.
    */
  def createTable(
      id: IcebergTableId,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default,
      location: Option[String] = None
  ): IcebergLoadedTable = createTableRequest(id, schema, options, location, stage = false)

  /**
    * Drops a table from the catalog. With `purge`, the catalog is asked to delete its files too;
    * without, the files stay where they are.
    */
  def dropTable(id: IcebergTableId, purge: Boolean = false): Unit =
    val uri =
      if purge then
        s"${tableUri(resolved, id)}?purgeRequested=true"
      else
        tableUri(resolved, id)
    expectSuccess(s"drop table ${id}", sendWrite(Request.delete(uri)))

  /** Renames or moves a table in the catalog; its files stay where they are */
  def renameTable(from: IcebergTableId, to: IcebergTableId): Unit =
    val body = JSONObject(Seq("source" -> identifier(from), "destination" -> identifier(to)))
    expectSuccess(
      s"rename table ${from} to ${to}",
      sendWrite(postJson(path(resolved, "tables", "rename"), body))
    )

  /** Registers an existing table by its metadata file, as table `id` */
  def registerTable(id: IcebergTableId, metadataLocation: String): IcebergLoadedTable =
    val r    = resolved
    val body = JSONObject(
      Seq("name" -> JSONString(id.name), "metadata-location" -> JSONString(metadataLocation))
    )
    loadedTable(
      id,
      json(
        s"register table ${id}",
        sendWrite(postJson(path(r, "namespaces", ns(r, id.namespace), "register"), body))
      )
    )

  // --- writes

  /**
    * A dataset writer of case classes to the table, as [[Parquet.newDatasetWriter]] writes to a
    * path: `options` sets the mode (append, overwrite), partitioning of a new table, and file
    * sizes. When the table doesn't exist, it is created with the schema of `A` as one commit with
    * the written rows (create table as select): other readers never see it empty. Closing the
    * writer commits through the catalog.
    */
  inline def newDatasetWriter[A](
      id: IcebergTableId,
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  )(using weaver: Weaver[A]): ParquetDatasetWriter[A] =
    val schema = ParquetSchema.fromSurface(Surface.of[A], options.writeOptions)
    val opts   = tableOptions(options)
    ParquetDatasetWriter.create(writeTarget(id, schema, opts), schema, opts, weaver)

  /** Writes rows to the table and commits them, as [[newDatasetWriter]] does */
  inline def writeDataset[A](
      id: IcebergTableId,
      rows: IterableOnce[A],
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  )(using weaver: Weaver[A]): Seq[WrittenFile] =
    val w = newDatasetWriter[A](id, options)
    try
      w.writeAll(rows)
      w.close()
      w.writtenFiles
    catch
      case e: Throwable =>
        w.abort()
        throw e

  /** A writer of records (maps, JSON, or value sequences) to the table, with `schema` */
  def newDatasetRecordWriter(
      id: IcebergTableId,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  ): ParquetDatasetRecordWriter =
    val opts = tableOptions(options)
    ParquetDatasetRecordWriter(
      DatasetWriterCore.create(writeTarget(id, schema, opts), schema, opts)
    )

  /** A writer of column batches to the table, with `schema` */
  def newDatasetBatchWriter(
      id: IcebergTableId,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions = ParquetDatasetWriteOptions.default
  ): ParquetDatasetBatchWriter =
    val opts = tableOptions(options)
    ParquetDatasetBatchWriter(DatasetWriterCore.create(writeTarget(id, schema, opts), schema, opts))

  /** Deletes the rows `filter` matches, merge-on-read, as [[Iceberg.deleteRows]] does */
  def deleteRows(id: IcebergTableId, filter: ParquetFilter): Long =
    Iceberg.withTarget(tableTarget(id))(Iceberg.deleteRowsAt(_, filter))

  /** Updates the rows `filter` matches, merge-on-read, as [[Iceberg.updateRows]] does */
  def updateRows(id: IcebergTableId, filter: ParquetFilter)(
      update: Map[String, Any] => Map[String, Any]
  ): Long =
    Iceberg.withTarget(tableTarget(id))(
      Iceberg.updateRowsAt(_, filter, Iceberg.RowCodec.maps, update)
    )

  /** Updates the rows `filter` matches as `A`, as [[Iceberg.updateRows]] does */
  def updateRows[A](id: IcebergTableId, filter: ParquetFilter)(
      update: A => A
  )(using weaver: Weaver[A]): Long =
    Iceberg.withTarget(tableTarget(id))(
      Iceberg.updateRowsAt(_, filter, Iceberg.RowCodec.of(weaver), update)
    )

  /** Commits schema and property changes, as [[Iceberg.alterTable]] does */
  def alterTable(id: IcebergTableId, changes: IcebergTableChange*): Unit =
    Iceberg.withTarget(tableTarget(id))(Iceberg.alterAt(_, changes))

  /**
    * Expires snapshots, as [[Iceberg.expireSnapshots]] does: then deletes the data, manifest, and
    * manifest-list files only expired snapshots referenced. Old metadata files are the catalog's to
    * clean up.
    */
  def expireSnapshots(id: IcebergTableId, retainLast: Int): Int =
    Iceberg.withTarget(tableTarget(id))(Iceberg.expireAt(_, retainLast))

  /** Compacts the table, as [[Iceberg.compactTable]] does */
  def compactTable(
      id: IcebergTableId,
      options: IcebergCompactionOptions = IcebergCompactionOptions.default
  ): IcebergCompaction = Iceberg.withTarget(tableTarget(id))(Iceberg.compactAt(_, options))

  def close(): Unit = synchronized {
    closed = true
    clientOpt.foreach(_.close())
    writeClientOpt.foreach(_.close())
    tokenClientOpt.foreach(_.close())
    clientOpt = None
    writeClientOpt = None
    tokenClientOpt = None
    cachedToken = None
  }

  override def toString: String = s"IcebergRestCatalog(${config})"

  // --- write internals

  /** A catalog table is always written as an Iceberg table, even before it has files */
  private[iceberg] def tableOptions(
      options: ParquetDatasetWriteOptions
  ): ParquetDatasetWriteOptions = options.withTableFormat(ParquetTableFormat.Iceberg)

  /** The target of a write to an existing table */
  private def tableTarget(id: IcebergTableId): DatasetTarget = targetOf(loadTable(id))

  /**
    * The target of a dataset write: the table, or, when it doesn't exist, a staged create whose
    * first commit creates it with the written rows
    */
  private[iceberg] def writeTarget(
      id: IcebergTableId,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions
  ): DatasetTarget =
    val table =
      try
        loadTable(id)
      catch
        case e: CloudException if e.code == CloudErrorCode.NotFound && e.statusCode.contains(404) =>
          createTableRequest(id, schema, options, None, stage = true)
    targetOf(table)

  /** The table's location as an object store target, with the catalog to commit through */
  private def targetOf(table: IcebergLoadedTable): DatasetTarget =
    val location = IcebergRestCatalog
      .str(table.metadata, "location")
      .map(_.stripSuffix("/"))
      .getOrElse(
        throw CloudException(
          CloudErrorCode.InvalidResponse,
          s"The catalog returned no location for ${table.id}"
        )
      )
    checkWritePaths(table.id, location, table.metadata)
    if !ParquetDataset.isObjectUri(location) then
      throw ParquetException(
        s"Uni writes catalog tables in object stores (s3://, gs://), but ${table
            .id} is at ${location}"
      )
    val probe = s"${location}/metadata/"
    val store = storeAt(table, probe).getOrElse(Parquet.storeFor(location))
    DatasetTarget.Objects(
      store,
      ParquetDataset.objectRoot(location),
      ownsStore = true,
      Some(RestTable(table.id))
    )

  /** Uni places files under `{location}/data` and `{location}/metadata` only */
  private def checkWritePaths(id: IcebergTableId, location: String, m: JSONObject): Unit =
    val props =
      m.get("properties") match
        case Some(o: JSONObject) =>
          IcebergRestStorage.stringMap(o)
        case _ =>
          Map.empty
    Seq("write.data.path" -> "data", "write.metadata.path" -> "metadata").foreach { (key, dir) =>
      props
        .get(key)
        .filter(_.stripSuffix("/") != s"${location}/${dir}")
        .foreach { p =>
          throw ParquetException(
            s"${id} sets ${key} to ${p}; Uni writes files only under ${location}/${dir}"
          )
        }
    }

  private def createTableRequest(
      id: IcebergTableId,
      schema: ParquetSchema,
      options: ParquetDatasetWriteOptions,
      location: Option[String],
      stage: Boolean
  ): IcebergLoadedTable =
    val (schemaJson, spec, props, version) = IcebergWrite.newTable(
      id.toString,
      schema,
      options.partitionBy,
      options.bucketBy,
      options.tableProperties
    )
    val r    = resolved
    val body = JSONObject(
      Seq("name" -> JSONString(id.name)) ++ location.map("location" -> JSONString(_)) ++
        Seq(
          "schema"         -> schemaJson,
          "partition-spec" -> spec,
          "stage-create"   -> JSONBoolean(stage),
          "properties"     ->
            stringObject(props + (IcebergWrite.FormatVersionProperty -> version.toString))
        )
    )
    val req = withDelegation(postJson(path(r, "namespaces", ns(r, id.namespace), "tables"), body))
    loadedTable(id, json(s"create table ${id}", sendWrite(req)))

  /** A table whose metadata the writer loads from and commits to this catalog */
  private class RestTable(id: IcebergTableId) extends IcebergCatalogTable:
    def name: String = id.toString

    def load(): Option[(String, JSONObject)] =
      try
        val t = loadTable(id)
        Some(metadataLocation(t) -> t.metadata)
      catch
        case e: CloudException if e.code == CloudErrorCode.NotFound =>
          None

    def commit(base: Option[JSONObject], metadata: JSONObject): IcebergCatalogTable.Outcome =
      val change =
        base match
          case Some(b) =>
            IcebergRestCommit.diff(b, metadata)
          case None =>
            IcebergRestCommit.create(metadata)
      val body                                               = change.toJSON(Some(identifier(id)))
      def unknown(e: Throwable): IcebergCatalogTable.Outcome = IcebergCatalogTable
        .Outcome
        .Unknown(
          IcebergCatalogTable.CommitStateUnknown(
            s"The commit to ${id} may or may not have landed: ${e.getMessage}",
            e
          )
        )
      try
        val resp = sendWrite(postJson(tableUri(resolved, id), body))
        resp.statusCode match
          case c if c >= 200 && c < 300 =>
            val location = str(json(s"commit to ${id}", resp), "metadata-location").getOrElse(
              throw CloudException(
                CloudErrorCode.InvalidResponse,
                s"The catalog returned no metadata-location for the commit to ${id}"
              )
            )
            IcebergCatalogTable.Outcome.Committed(location)
          case 409 =>
            IcebergCatalogTable.Outcome.Conflict
          case 500 | 502 | 504 =>
            try
              fail(s"commit to ${id}", resp)
            catch
              case e: CloudException =>
                unknown(e)
          case _ =>
            fail(s"commit to ${id}", resp)
      catch
        case e: CloudException =>
          throw e
        case NonFatal(e) =>
          // The request may have reached the catalog before the connection failed
          unknown(e)
      end try

    end commit

    override def toString: String = s"RestTable(${id})"

  end RestTable

  private def identifier(id: IcebergTableId): JSONObject = JSONObject(
    Seq(
      "namespace" -> JSONArray(id.namespace.levels.map(JSONString(_)).toIndexedSeq),
      "name"      -> JSONString(id.name)
    )
  )

  private def postJson(uri: String, body: JSONObject): Request = Request
    .post(uri)
    .withJsonContent(body.toJSON)

  private def sendWrite(req: Request): Response = send(req, writeClient)

  private def expectSuccess(op: String, resp: Response): Unit =
    if !resp.isSuccessful then
      fail(op, resp)

  // --- requests

  private def metadataLocation(table: IcebergLoadedTable): String = table
    .metadataLocation
    .getOrElse(
      throw CloudException(
        CloudErrorCode.InvalidResponse,
        s"The catalog returned no metadata-location for ${table.id}"
      )
    )

  private def withDelegation(req: Request): Request =
    if config.vendedCredentials then
      req.setHeader(AccessDelegationHeader, "vended-credentials")
    else
      req

  private def tableUri(r: Resolved, id: IcebergTableId): String = path(
    r,
    "namespaces",
    ns(r, id.namespace),
    "tables",
    URLEncoder.encode(id.name)
  )

  private def ns(r: Resolved, namespace: IcebergNamespace): String = URLEncoder.encode(
    namespace.levels.mkString(r.separator)
  )

  private def path(r: Resolved, segments: String*): String =
    (Seq(r.base, "v1") ++ r.prefix.toSeq ++ segments).mkString("/")

  private def resolved: Resolved = synchronized {
    resolvedOpt.getOrElse {
      val query = config.warehouse.map("warehouse" -> _).toSeq
      val o     = json(
        "read the catalog config",
        send(Request.get(withQuery(s"${config.uri}/v1/config", query)))
      )
      val props = stringMap(o, "defaults") ++ config.properties ++ stringMap(o, "overrides")
      val r     = Resolved(
        base = props.get("uri").map(_.stripSuffix("/")).map(checkSecure).getOrElse(config.uri),
        prefix = props.get("prefix").map(_.stripPrefix("/").stripSuffix("/")).filter(_.nonEmpty),
        separator = props
          .get("namespace-separator")
          .map(URLEncoder.decode)
          .filter(_.nonEmpty)
          .getOrElse(DefaultSeparator),
        properties = props,
        endpoints =
          arr(o, "endpoints")
            .collect { case JSONString(s) =>
              s
            }
            .toSet
      )
      resolvedOpt = Some(r)
      r
    }
  }

  private def paged[A](op: String, uri: String, query: Seq[(String, String)])(
      items: JSONObject => Seq[A]
  ): Seq[A] =
    val out                                                  = Seq.newBuilder[A]
    def loop(token: Option[String], seen: Set[String]): Unit =
      val q = query ++ config.pageSize.map("pageSize" -> _.toString) ++ token.map("pageToken" -> _)
      val o = json(op, send(Request.get(withQuery(uri, q))))
      out ++= items(o)
      str(o, "next-page-token").filter(_.nonEmpty) match
        case Some(next) if seen.contains(next) =>
          throw CloudException(
            CloudErrorCode.InvalidResponse,
            s"The catalog repeated a page token while trying to ${op}"
          )
        case Some(next) =>
          loop(Some(next), seen + next)
        case None =>
    loop(None, Set.empty)
    out.result()

  /** Sends a catalog request with auth and headers; on a 401 with OAuth2, gets a new token once */
  private def send(req: Request, c: => HttpSyncClient = client): Response =
    val base =
      config
        .headers
        .foldLeft(req.setHeader("Accept", "application/json"))((r, kv) => r.setHeader(kv._1, kv._2))
    val sent = authorize(base)
    val resp = exchange(c, sent)
    config.auth match
      case _: IcebergRestAuth.OAuth2 if resp.statusCode == 401 =>
        synchronized {
          // Another thread may have fetched a new token already
          if cachedToken.map(t => s"Bearer ${t._1}") == sent.header("Authorization") then
            cachedToken = None
        }
        exchange(c, authorize(base))
      case _ =>
        resp

  private def authorize(req: Request): Request =
    config.auth match
      case IcebergRestAuth.Anonymous =>
        req
      case IcebergRestAuth.Bearer(token) =>
        req.withBearerToken(token)
      case o: IcebergRestAuth.OAuth2 =>
        req.withBearerToken(oauthToken(o))
      case s: IcebergRestAuth.SigV4 =>
        sign(req, s)

  private def sign(req: Request, s: IcebergRestAuth.SigV4): Request =
    val creds: AwsCredentials = s
      .credentials
      .credentials
      .getOrElse(
        throw CloudException(
          CloudErrorCode.NoCredentials,
          s"No AWS credentials (${s.credentials.name}) to sign Iceberg REST requests"
        )
      )
    val (authority, rawPath, rawQuery) = splitUri(req.uri)
    val query                          = rawQuery
      .toSeq
      .flatMap(_.split("&"))
      .filter(_.nonEmpty)
      .map { kv =>
        val i = kv.indexOf('=')
        if i < 0 then
          (URLEncoder.decode(kv), "")
        else
          (URLEncoder.decode(kv.substring(0, i)), URLEncoder.decode(kv.substring(i + 1)))
      }
    // Services other than S3 sign the path encoded once more
    val canonicalPath =
      if s.service == "s3" then
        rawPath
      else
        rawPath.split("/", -1).map(URLEncoder.encode).mkString("/")
    val payload = req.content.asBytes.getOrElse(Array.emptyByteArray)
    SigV4
      .signHeaders(
        SigV4Request(
          req.method.toString,
          authority,
          canonicalPath,
          query,
          Nil,
          Sha256.hex(payload)
        ),
        creds,
        s.region,
        s.service,
        clock()
      )
      .foldLeft(req)((r, kv) => r.setHeader(kv._1, kv._2))

  end sign

  private def oauthToken(o: IcebergRestAuth.OAuth2): String = synchronized {
    val now = clock()
    cachedToken match
      case Some((token, expires)) if expires.forall(now < _ - RefreshMarginMillis) =>
        token
      case _ =>
        val endpoint = o
          .serverUri
          .orElse(config.properties.get("oauth2-server-uri"))
          .getOrElse(s"${config.uri}/v1/oauth/tokens")
        if !AuthHttp.isSecure(endpoint) then
          throw CloudException(
            CloudErrorCode.InvalidConfig,
            "The OAuth2 token endpoint must use HTTPS (plain HTTP only to loopback)"
          )
        val form = Seq(
          "grant_type"    -> "client_credentials",
          "client_id"     -> o.clientId,
          "client_secret" -> o.clientSecret,
          "scope"         -> o.scope
        ).map((k, v) => s"${URLEncoder.encode(k)}=${URLEncoder.encode(v)}").mkString("&")
        val resp = exchange(
          tokenClient,
          Request
            .post(endpoint)
            .setHeader("Accept", "application/json")
            .setHeader("Content-Type", "application/x-www-form-urlencoded")
            .withContent(HttpContent.bytes(form.getBytes("UTF-8")))
        )
        if !resp.isSuccessful then
          // The token endpoint's error code only: its description may echo the request
          val code = parseObject(resp)
            .flatMap(str(_, "error"))
            .filter(_.matches("[A-Za-z0-9_.-]{1,64}"))
            .map(c => s": ${c}")
            .getOrElse("")
          throw CloudException(
            if resp.statusCode == 401 || resp.statusCode == 403 || resp.statusCode == 400 then
              CloudErrorCode.InvalidCredentials
            else
              CloudErrorCode.InvalidResponse
            ,
            s"The OAuth2 token request for client ${o.clientId} failed: HTTP ${resp
                .statusCode}${code}",
            Some(resp.statusCode)
          )
        val body  = parseObject(resp).getOrElse(JSONObject(Seq.empty))
        val token = str(body, "access_token").getOrElse(
          throw CloudException(
            CloudErrorCode.InvalidResponse,
            "The OAuth2 token response has no access_token"
          )
        )
        val tokenType = str(body, "token_type").getOrElse("bearer").toLowerCase
        if tokenType != "bearer" && tokenType != "n_a" then
          throw CloudException(
            CloudErrorCode.InvalidResponse,
            s"Unsupported OAuth2 token type: ${tokenType.take(32)}"
          )
        val expires = body
          .get("expires_in")
          .collect { case n: JSONNumber =>
            now + IcebergRestStorage.toLong(n) * 1000L
          }
        cachedToken = Some((token, expires))
        token
    end match
  }

  // --- responses

  private def json(op: String, resp: Response): JSONObject =
    if !resp.isSuccessful then
      fail(op, resp)
    parseObject(resp).getOrElse(
      throw CloudException(
        CloudErrorCode.InvalidResponse,
        s"Iceberg REST ${op}: the response is not a JSON object",
        Some(resp.statusCode)
      )
    )

  private def fail(op: String, resp: Response): Nothing =
    val err = parseObject(resp)
      .flatMap(_.get("error"))
      .collect { case e: JSONObject =>
        e
      }
    val tpe  = err.flatMap(str(_, "type")).filter(_.matches("[A-Za-z0-9_.$-]{1,128}"))
    val msg  = err.flatMap(str(_, "message")).map(short)
    val code =
      resp.statusCode match
        case 401 | 403 =>
          CloudErrorCode.AccessDenied
        case 404 =>
          CloudErrorCode.NotFound
        case _ =>
          CloudErrorCode.InvalidResponse
    throw CloudException(
      code,
      s"Iceberg REST ${op} failed: HTTP ${resp.statusCode}${tpe
          .map(t => s" ${t}")
          .getOrElse("")}${msg.map(m => s": ${m}").getOrElse("")}",
      Some(resp.statusCode)
    )

end IcebergRestCatalog

object IcebergRestCatalog:
  val AccessDelegationHeader: String = "X-Iceberg-Access-Delegation"
  val CredentialsEndpoint: String    =
    "GET /v1/{prefix}/namespaces/{namespace}/tables/{table}/credentials"

  private val DefaultSeparator: String = "\u001f"

  /** Tokens are fetched again this long before they expire */
  private val RefreshMarginMillis: Long = 60 * 1000L

  private case class Resolved(
      base: String,
      prefix: Option[String],
      separator: String,
      properties: Map[String, String],
      endpoints: Set[String]
  )

  private def withQuery(uri: String, query: Seq[(String, String)]): String =
    if query.isEmpty then
      uri
    else
      s"${uri}?${query
          .map((k, v) => s"${URLEncoder.encode(k)}=${URLEncoder.encode(v)}")
          .mkString("&")}"

  /** (authority, path, query) of an absolute URI, the path still encoded */
  private def splitUri(uri: String): (String, String, Option[String]) =
    val afterScheme = uri.substring(uri.indexOf("://") + 3)
    val slash       = afterScheme.indexOf('/')
    val authority   =
      if slash < 0 then
        afterScheme
      else
        afterScheme.substring(0, slash)
    val rest =
      if slash < 0 then
        "/"
      else
        afterScheme.substring(slash)
    rest.indexOf('?') match
      case -1 =>
        (authority, rest, None)
      case i =>
        (authority, rest.substring(0, i), Some(rest.substring(i + 1)))

  /** Returns HTTP error responses instead of throwing; connection failures still throw */
  private def exchange(client: HttpSyncClient, req: Request): Response =
    try
      client.send(req)
    catch
      case e: HttpMaxRetryException if hasResponse(e.getCause) =>
        e.response
      case e: HttpException if e.response.isDefined =>
        e.response.get

  private def hasResponse(cause: Throwable): Boolean =
    cause match
      case e: HttpException =>
        e.response.isDefined
      case e: HttpMaxRetryException =>
        hasResponse(e.getCause)
      case _ =>
        false

  private def parseObject(resp: Response): Option[JSONObject] =
    try
      resp.contentAsString.filter(_.nonEmpty).map(JSON.parse) match
        case Some(o: JSONObject) =>
          Some(o)
        case _ =>
          None
    catch
      case _: Exception =>
        None

  private[iceberg] def str(o: JSONObject, key: String): Option[String] = o
    .get(key)
    .collect { case JSONString(s) =>
      s
    }

  private def arr(o: JSONObject, key: String): IndexedSeq[JSONValue] =
    o.get(key) match
      case Some(JSONArray(v)) =>
        v
      case _ =>
        IndexedSeq.empty

  private def stringObject(m: Map[String, String]): JSONObject = JSONObject(
    m.toSeq.sortBy(_._1).map((k, v) => k -> JSONString(v))
  )

  private def stringMap(o: JSONObject, key: String): Map[String, String] =
    o.get(key) match
      case Some(m: JSONObject) =>
        IcebergRestStorage.stringMap(m)
      case _ =>
        Map.empty

  private def storageCredentials(o: JSONObject): Seq[IcebergStorageCredential] = arr(
    o,
    "storage-credentials"
  ).collect { case c: JSONObject =>
    IcebergStorageCredential(
      str(c, "prefix").getOrElse(""),
      c.get("config") match
        case Some(m: JSONObject) =>
          IcebergRestStorage.stringMap(m)
        case _ =>
          Map.empty
    )
  }

  /** One line of at most 300 characters, for messages from the server */
  private def short(msg: String): String =
    val line = msg.linesIterator.nextOption().getOrElse("").trim
    if line.length > 300 then
      s"${line.take(300)}..."
    else
      line

end IcebergRestCatalog
