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

import wvlet.uni.cloud.CloudEnv
import wvlet.uni.cloud.parquet.ParquetDatasetWriteOptions
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetType
import wvlet.uni.cloud.parquet.ParquetWriteMode
import wvlet.uni.cloud.storage.ObjectStore
import wvlet.uni.cloud.storage.ObjectUri
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.ListOptions
import wvlet.uni.test.UniTest

/**
  * Writes external Delta tables through a running Unity Catalog server. Skipped unless
  * `UNI_UC_TEST_URI` is set; `.github/scripts/uc-live-check.sh` starts open-source Unity Catalog
  * and sets these:
  *
  *   - `UNI_UC_TEST_CATALOG`: an existing catalog (default `unity`)
  *   - `UNI_UC_TEST_TOKEN`: a bearer token, if the server needs one
  *   - `UNI_UC_TEST_LOCAL_ROOT`: a `file:` folder that the server and this test share
  *   - `UNI_UC_TEST_S3_ROOT`: an `s3://` folder under an external location that vends keys
  *   - `UNI_UC_TEST_S3_CONDITIONAL_WRITES`: `true` when that storage honors `If-None-Match`
  *   - `UNI_UC_TEST_KEEP`: `true` keeps the tables, for reading them with another engine
  */
class UnityCatalogLiveTest extends UniTest:
  FileSystemInit.init()

  private val uri     = CloudEnv.get("UNI_UC_TEST_URI").filter(_.nonEmpty)
  private val catalog = CloudEnv.get("UNI_UC_TEST_CATALOG").filter(_.nonEmpty).getOrElse("unity")
  private val keep    = CloudEnv.get("UNI_UC_TEST_KEEP").contains("true")

  private def catalogClient(): UnityCatalog =
    var config = UnityCatalogConfig().withUri(uri.get)
    CloudEnv.get("UNI_UC_TEST_TOKEN").filter(_.nonEmpty).foreach(t => config = config.withToken(t))
    if CloudEnv.get("UNI_UC_TEST_S3_CONDITIONAL_WRITES").contains("true") then
      config = config.withS3ConditionalWrites(true)
    UnityCatalog(config)

  private def root(name: String): String =
    if uri.isEmpty then
      skip("Set UNI_UC_TEST_URI to run Unity Catalog live checks")
    CloudEnv
      .get(name)
      .filter(_.nonEmpty)
      .map(_.stripSuffix("/"))
      .getOrElse(skip(s"Set ${name} to write tables there"))

  private val schema = ParquetSchema
    .builder("events")
    .required("id", ParquetType.INT64)
    .optional("country", ParquetType.STRING)
    .build()

  private def mode(m: ParquetWriteMode) = ParquetDatasetWriteOptions.default.withMode(m)

  /**
    * Creates a schema and an external DELTA table on an empty location under `root`, writes every
    * mode, and returns the table's log files; `deleteFiles` removes the table's folder
    */
  private def roundTrip(root: String)(
      logFiles: (UnityCatalog, String, String) => Seq[String],
      deleteFiles: (UnityCatalog, String, String) => Unit
  ): Unit =
    val uc         = catalogClient()
    val schemaName = s"uni_live_${System.currentTimeMillis()}"
    val fullName   = s"${catalog}.${schemaName}.events"
    val location   = s"${root}/${schemaName}/events"
    try
      uc.createSchema(catalog, schemaName)
      val created = uc.createTable(
        fullName,
        schema,
        "DELTA",
        location,
        partitionBy = Seq("country")
      )
      created.dataSourceFormat shouldBe Some("DELTA")
      created.tableType shouldBe Some("EXTERNAL")

      def write(rows: Seq[(Long, String)], m: ParquetWriteMode): Unit =
        val w = uc.newDatasetRecordWriter(fullName, schema, mode(m))
        try rows.foreach((id, c) => w.write(Map("id" -> id, "country" -> c)))
        finally w.close()
      def rows: Seq[(Long, String)] =
        val ds = uc.dataset(fullName)
        try
          ds.readRows()
            .map(r => (r("id").asInstanceOf[Long], r("country").asInstanceOf[String]))
            .toSeq
            .sorted
        finally ds.close()

      write(Seq(1L -> "jp", 2L -> "us"), ParquetWriteMode.ErrorIfExists)
      rows shouldBe Seq(1L -> "jp", 2L -> "us")
      write(Seq(3L -> "jp"), ParquetWriteMode.Append)
      rows shouldBe Seq(1L -> "jp", 2L -> "us", 3L -> "jp")
      write(Seq(10L -> "jp"), ParquetWriteMode.OverwritePartitions)
      rows shouldBe Seq(2L -> "us", 10L -> "jp")
      write(Seq(20L -> "us"), ParquetWriteMode.Overwrite)
      rows shouldBe Seq(20L -> "us")
      logFiles(uc, fullName, location).filter(_.endsWith(".json")).map(_.split('/').last) shouldBe
        (0 to 3).map(v => f"${v}%020d.json")
    finally
      if keep then
        info(s"Kept ${fullName} at ${location}")
        uc.close()
      else
        cleanUp(uc, fullName, location, deleteFiles)
    end try

  end roundTrip

  private def cleanUp(
      uc: UnityCatalog,
      fullName: String,
      location: String,
      deleteFiles: (UnityCatalog, String, String) => Unit
  ): Unit =
    // Best effort, so a failed cleanup never hides why the round trip failed
    def attempt(what: String)(f: => Unit): Unit =
      try
        f
      catch
        case e: Exception =>
          warn(s"Could not ${what} for ${fullName}: ${e.getMessage}")
    try
      attempt("delete the files")(deleteFiles(uc, fullName, location))
      attempt("drop the table")(uc.dropTable(fullName))
      attempt("drop the schema")(uc.dropSchema(catalog, fullName.split('.')(1), force = true))
    finally
      uc.close()

  test("write an external Delta table on a local storage root") {
    val dir                    = root("UNI_UC_TEST_LOCAL_ROOT")
    def path(location: String) = location.stripPrefix("file://").stripPrefix("file:")
    roundTrip(dir)(
      (_, _, location) =>
        FileSystem.list(s"${path(location)}/_delta_log", ListOptions.default).map(_.path).sorted,
      (_, _, location) =>
        val schemaDir = path(location).stripSuffix("/events")
        if FileSystem.exists(schemaDir) then
          FileSystem.deleteRecursively(schemaDir)
    )
  }

  test("write an external Delta table on S3 with vended keys") {
    val dir = root("UNI_UC_TEST_S3_ROOT")
    // The table's folder, through the store that Unity Catalog vends for writing it
    def withFolder[A](uc: UnityCatalog, fullName: String)(f: (ObjectStore, ObjectUri) => A): A =
      uc.storeOf(uc.getTable(fullName), "READ_WRITE") match
        case Some(v) =>
          val folder = ObjectUri.parse(s"${v.root.stripSuffix("/")}/")
          try f(v.store, folder)
          finally v.store.close()
        case None =>
          fail(s"Unity Catalog vended no credentials for ${fullName}")
    roundTrip(dir)(
      (uc, fullName, _) =>
        withFolder(uc, fullName)((store, folder) =>
          store.list(folder.resolve("_delta_log/")).map(_.uri.key).sorted
        ),
      (uc, fullName, _) =>
        withFolder(uc, fullName)((store, folder) =>
          store.list(folder).foreach(o => store.delete(o.uri))
        )
    )
  }

end UnityCatalogLiveTest
