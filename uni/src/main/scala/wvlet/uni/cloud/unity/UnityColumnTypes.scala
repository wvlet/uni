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
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.json.JSON.*

/**
  * Unity Catalog column types (`type_name`, `type_text`, and the Spark field JSON in `type_json`)
  * for the columns of a Parquet schema
  */
private[unity] object UnityColumnTypes:

  /** A column's type in Unity Catalog's three forms */
  case class ColumnType(typeName: String, typeText: String, sparkType: JSONValue)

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

  /** The Spark field JSON that `type_json` holds */
  private def field(name: String, t: ColumnType, nullable: Boolean): JSONObject = JSONObject(
    Seq(
      "name"     -> JSONString(name),
      "type"     -> t.sparkType,
      "nullable" -> JSONBoolean(nullable),
      "metadata" -> JSONObject(Seq.empty)
    )
  )

  private def simple(typeName: String, sparkName: String, text: String): ColumnType = ColumnType(
    typeName,
    text,
    JSONString(sparkName)
  )

  /** The column type of a field, or an error naming the field and its type */
  def typeOf(f: ParquetField): ColumnType =
    f match
      case p: ParquetField.Primitive if p.isRepeated =>
        unsupported(f, "a repeated primitive (legacy list)")
      case p: ParquetField.Primitive =>
        primitive(p)
      case g: ParquetField.Group =>
        g.logicalType match
          case Some(LogicalType.List) =>
            val element = g
              .children
              .headOption
              .collect { case r: ParquetField.Group =>
                r
              }
              .flatMap(_.children.headOption)
              .getOrElse(unsupported(f, "a LIST without an element"))
            val e = typeOf(element)
            ColumnType(
              "ARRAY",
              s"array<${e.typeText}>",
              JSONObject(
                Seq(
                  "type"         -> JSONString("array"),
                  "elementType"  -> e.sparkType,
                  "containsNull" -> JSONBoolean(element.isOptional)
                )
              )
            )
          case Some(LogicalType.Map) =>
            val kv = g
              .children
              .headOption
              .collect { case r: ParquetField.Group =>
                r
              }
              .filter(_.children.size == 2)
              .getOrElse(unsupported(f, "a MAP without a key and a value"))
            val k = typeOf(kv.children(0))
            val v = typeOf(kv.children(1))
            ColumnType(
              "MAP",
              s"map<${k.typeText},${v.typeText}>",
              JSONObject(
                Seq(
                  "type"              -> JSONString("map"),
                  "keyType"           -> k.sparkType,
                  "valueType"         -> v.sparkType,
                  "valueContainsNull" -> JSONBoolean(kv.children(1).isOptional)
                )
              )
            )
          case None =>
            val fields = g.children.map(c => c -> typeOf(c))
            ColumnType(
              "STRUCT",
              s"struct<${fields.map((c, t) => s"${c.name}:${t.typeText}").mkString(",")}>",
              JSONObject(
                Seq(
                  "type"   -> JSONString("struct"),
                  "fields" ->
                    JSONArray(fields.map((c, t) => field(c.name, t, c.isOptional)).toIndexedSeq)
                )
              )
            )
          case Some(other) =>
            unsupported(f, s"a ${other} group")

  private def primitive(p: ParquetField.Primitive): ColumnType =
    (p.physicalType, p.logicalType) match
      case (_, Some(LogicalType.Decimal(scale, precision))) =>
        if precision > 38 then
          unsupported(p, s"DECIMAL(${precision}, ${scale}) (Unity Catalog allows precision 38)")
        val text = s"decimal(${precision},${scale})"
        simple("DECIMAL", text, text)
      case (PhysicalType.BOOLEAN, None) =>
        simple("BOOLEAN", "boolean", "boolean")
      case (PhysicalType.INT32, Some(LogicalType.Integer(8, true))) =>
        simple("BYTE", "byte", "tinyint")
      case (PhysicalType.INT32, Some(LogicalType.Integer(16, true))) =>
        simple("SHORT", "short", "smallint")
      case (PhysicalType.INT32, None | Some(LogicalType.Integer(32, true))) =>
        simple("INT", "integer", "int")
      case (PhysicalType.INT32, Some(LogicalType.Date)) =>
        simple("DATE", "date", "date")
      case (PhysicalType.INT64, None | Some(LogicalType.Integer(64, true))) =>
        simple("LONG", "long", "bigint")
      case (PhysicalType.INT64, Some(LogicalType.Timestamp(true, _))) =>
        simple("TIMESTAMP", "timestamp", "timestamp")
      case (PhysicalType.INT64, Some(LogicalType.Timestamp(false, _))) =>
        simple("TIMESTAMP_NTZ", "timestamp_ntz", "timestamp_ntz")
      case (PhysicalType.FLOAT, None) =>
        simple("FLOAT", "float", "float")
      case (PhysicalType.DOUBLE, None) =>
        simple("DOUBLE", "double", "double")
      case (
            PhysicalType.BYTE_ARRAY,
            Some(LogicalType.String | LogicalType.Enum | LogicalType.Json)
          ) =>
        simple("STRING", "string", "string")
      case (PhysicalType.BYTE_ARRAY | PhysicalType.FIXED_LEN_BYTE_ARRAY, None) =>
        simple("BINARY", "binary", "binary")
      case (physical, logical) =>
        unsupported(
          p,
          s"${physical}${logical
              .map(l => s" (${l})")
              .getOrElse("")}, which Unity Catalog has no type for"
        )

  private def unsupported(f: ParquetField, what: String): Nothing =
    throw CloudException(CloudErrorCode.Unsupported, s"Column ${f.pathString} is ${what}")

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

  // CHAR and VARCHAR columns are written as strings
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
