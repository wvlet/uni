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
import wvlet.uni.cloud.delta.DeltaSchema
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.json.JSON.*

/**
  * Unity Catalog column types (`type_name`, `type_text`, and the Spark field JSON in `type_json`)
  * for the columns of a Parquet schema
  */
private[unity] object UnityColumnTypes:

  type ColumnType = DeltaSchema.ColumnType

  /** The columns of `schema` for a create-table request, with `partitionBy` in that order */
  def columns(schema: ParquetSchema, partitionBy: Seq[String]): Seq[JSONObject] =
    val missing = partitionBy.filterNot(p => schema.fields.exists(_.name == p))
    if missing.nonEmpty then
      throw IllegalArgumentException(
        s"Partition columns not in the schema: ${missing.mkString(", ")}"
      )
    schema
      .fields
      .zipWithIndex
      .map { (f, i) =>
        val t         = typeOf(f)
        val partition =
          partitionBy.indexOf(f.name) match
            case -1 =>
              Nil
            case n =>
              Seq("partition_index" -> JSONLong(n))
        JSONObject(
          Seq(
            "name"      -> JSONString(f.name),
            "type_name" -> JSONString(t.typeName),
            "type_text" -> JSONString(t.typeText),
            "type_json" -> JSONString(field(f.name, t, f.isOptional).toJSON),
            "position"  -> JSONLong(i),
            "nullable"  -> JSONBoolean(f.isOptional)
          ) ++ partition
        )
      }

  private def field(name: String, t: ColumnType, nullable: Boolean): JSONObject = DeltaSchema.field(
    name,
    t,
    nullable
  )

  /** The column type of a field, or an `Unsupported` error naming the field and its type */
  def typeOf(f: ParquetField): ColumnType =
    try
      DeltaSchema.typeOf(f)
    catch
      case e: ParquetException =>
        throw CloudException(CloudErrorCode.Unsupported, e.getMessage, cause = e)

  /**
    * Checks that a write's columns match the table's: the same names in the same order, with the
    * same types. Fails with the first column that differs.
    */
  def checkColumns(table: UnityTableInfo, schema: ParquetSchema): Unit =
    val expected                       = table.columns.sortBy(_.position)
    val written                        = schema.fields
    def mismatch(msg: String): Nothing =
      throw CloudException(
        CloudErrorCode.InvalidConfig,
        s"The rows don't match the columns of ${table.fullName}: ${msg}"
      )
    if expected.isEmpty then
      mismatch("Unity Catalog lists no columns for the table")
    expected
      .zip(written)
      .foreach { (c, f) =>
        if !c.name.equalsIgnoreCase(f.name) then
          mismatch(s"expected column ${c.name}, but the rows have ${f.name}")
        val t = typeOf(f)
        if !sameType(c, t) then
          mismatch(s"column ${c.name} is ${c.typeText}, but the rows have ${t.typeText}")
      }
    if expected.size > written.size then
      mismatch(s"column ${expected(written.size).name} is missing")
    if written.size > expected.size then
      mismatch(s"column ${written(expected.size).name} is not in the table")

  private def sameType(c: UnityColumn, t: ColumnType): Boolean =
    val name = c.typeName.toUpperCase
    if name == "CHAR" || name == "VARCHAR" then
      t.typeName == "STRING"
    else if Set("ARRAY", "MAP", "STRUCT", "DECIMAL").contains(name) then
      name == t.typeName && normalize(c.typeText) == normalize(t.typeText)
    else
      name == t.typeName

  private def normalize(typeText: String): String = typeText.toLowerCase.replaceAll("\\s+", "")

end UnityColumnTypes
