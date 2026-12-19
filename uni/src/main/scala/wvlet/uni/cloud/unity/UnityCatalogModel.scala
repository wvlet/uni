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

/** A catalog, the top level of Unity Catalog's three-level names */
case class UnityCatalogInfo(
    name: String,
    comment: Option[String] = None,
    properties: Map[String, String] = Map.empty
)

/** A schema in a catalog */
case class UnitySchemaInfo(
    catalogName: String,
    name: String,
    comment: Option[String] = None,
    properties: Map[String, String] = Map.empty
):
  def fullName: String = s"${catalogName}.${name}"

/**
  * A column as Unity Catalog describes it
  *
  * @param typeText
  *   the type in SQL, such as `bigint` or `array<string>`
  * @param typeName
  *   the type's kind, such as `LONG`, `STRING`, or `ARRAY`
  * @param partitionIndex
  *   the column's place among the partition columns, when it is one
  */
case class UnityColumn(
    name: String,
    typeText: String,
    typeName: String,
    position: Int,
    nullable: Boolean = true,
    partitionIndex: Option[Int] = None,
    comment: Option[String] = None
)

/**
  * A table (or view) in a schema
  *
  * @param tableId
  *   the id that temporary credentials are asked for
  * @param tableType
  *   `MANAGED`, `EXTERNAL`, `VIEW`, and others
  * @param dataSourceFormat
  *   `DELTA`, `ICEBERG` (Databricks managed Iceberg), `PARQUET`, `CSV`, and others; None for views
  * @param storageLocation
  *   the table's root, such as `s3://bucket/path`; None for views
  */
case class UnityTableInfo(
    catalogName: String,
    schemaName: String,
    name: String,
    tableId: Option[String] = None,
    tableType: Option[String] = None,
    dataSourceFormat: Option[String] = None,
    storageLocation: Option[String] = None,
    columns: Seq[UnityColumn] = Seq.empty,
    properties: Map[String, String] = Map.empty,
    comment: Option[String] = None
):
  def fullName: String = s"${catalogName}.${schemaName}.${name}"

  /** A Delta table that also keeps Iceberg metadata (UniForm), read through the Iceberg side */
  def isUniformIceberg: Boolean = properties
    .get("delta.universalFormat.enabledFormats")
    .exists(_.split(",").map(_.trim.toLowerCase).contains("iceberg"))

  override def toString: String =
    s"UnityTableInfo(${fullName}, format=${dataSourceFormat.getOrElse(
        "-"
      )}, location=${storageLocation.getOrElse("-")})"

end UnityTableInfo
