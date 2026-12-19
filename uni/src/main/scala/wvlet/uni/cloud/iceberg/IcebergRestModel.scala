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

import wvlet.uni.json.JSON.JSONObject

/** A catalog namespace: one level (`db`) or nested levels (`a`, `b`) */
case class IcebergNamespace(levels: Seq[String]):
  def isRoot: Boolean                        = levels.isEmpty
  def child(level: String): IcebergNamespace = IcebergNamespace(levels :+ level)
  def table(name: String): IcebergTableId    = IcebergTableId(this, name)
  override def toString: String              = levels.mkString(".")

object IcebergNamespace:
  /** The top level, whose children [[IcebergRestCatalog.listNamespaces]] lists by default */
  val root: IcebergNamespace = IcebergNamespace(Seq.empty)

  def of(levels: String*): IcebergNamespace = IcebergNamespace(levels)

/** A table in a namespace */
case class IcebergTableId(namespace: IcebergNamespace, name: String):
  override def toString: String =
    if namespace.isRoot then
      name
    else
      s"${namespace}.${name}"

object IcebergTableId:
  /** `of("db", "events")` is table `events` in namespace `db`; more levels nest the namespace */
  def of(namespaceAndName: String*): IcebergTableId =
    require(namespaceAndName.size >= 2, "Give the namespace levels, then the table name")
    IcebergTableId(IcebergNamespace(namespaceAndName.init), namespaceAndName.last)

/**
  * Storage credentials that a catalog vended for paths under `prefix`. `toString` hides `config`,
  * which holds secrets.
  */
case class IcebergStorageCredential(prefix: String, config: Map[String, String]):
  override def toString: String =
    s"IcebergStorageCredential(prefix=${prefix}, keys=${config.keys.toSeq.sorted.mkString(",")})"

/**
  * A table as the catalog's load-table call returned it
  *
  * @param metadataLocation
  *   the current `.metadata.json` file; a table without one (staged) can't be read
  * @param metadata
  *   the table metadata the catalog sent
  * @param config
  *   table-specific settings, with vended storage credentials when the catalog sent them
  * @param storageCredentials
  *   vended credentials by path prefix (newer catalogs send these instead of `config` keys)
  */
case class IcebergLoadedTable(
    id: IcebergTableId,
    metadataLocation: Option[String],
    metadata: JSONObject,
    config: Map[String, String],
    storageCredentials: Seq[IcebergStorageCredential]
):
  /** The credential settings for `path`: the longest matching vended prefix, else `config` */
  def storageConfigFor(path: String): Map[String, String] = storageCredentials
    .filter(c => path.startsWith(c.prefix))
    .maxByOption(_.prefix.length)
    .map(c => config ++ c.config)
    .getOrElse(config)

  override def toString: String =
    s"IcebergLoadedTable(${id}, metadataLocation=${metadataLocation.getOrElse("-")})"
