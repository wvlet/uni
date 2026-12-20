package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.json.JSON.*

/**
  * The Spark types of a Parquet schema, as a Delta log's `schemaString` and Unity Catalog's column
  * `type_json` record them
  */
private[cloud] object DeltaSchema:

  /**
    * A column's type: Unity Catalog's `type_name` and `type_text`, and the Spark type JSON that
    * Delta and `type_json` hold
    */
  case class ColumnType(typeName: String, typeText: String, sparkType: JSONValue)

  /** The Spark struct of a schema's top-level fields, as `schemaString` holds it */
  def schemaJson(schema: ParquetSchema): JSONObject = JSONObject(
    Seq(
      "type"   -> JSONString("struct"),
      "fields" ->
        JSONArray(schema.fields.map(f => field(f.name, typeOf(f), f.isOptional)).toIndexedSeq)
    )
  )

  /** A Spark struct field */
  def field(name: String, t: ColumnType, nullable: Boolean): JSONObject = JSONObject(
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

  /** The column type of a field, or a [[ParquetException]] naming the field and its type */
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
          unsupported(p, s"DECIMAL(${precision}, ${scale}), over the Spark limit of precision 38")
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
          s"${physical}${logical.map(l => s" (${l})").getOrElse("")}, which Spark has no type for"
        )

  private def unsupported(f: ParquetField, what: String): Nothing =
    throw ParquetException(s"Column ${f.pathString} is ${what}")

  /** Whether a type, at any depth, is TIMESTAMP_NTZ, which needs the `timestampNtz` feature */
  def hasTimestampNtz(t: JSONValue): Boolean =
    t match
      case JSONString(s) =>
        s == "timestamp_ntz"
      case o: JSONObject =>
        o.v.exists((_, v) => hasTimestampNtz(v))
      case JSONArray(vs) =>
        vs.exists(hasTimestampNtz)
      case _ =>
        false

  /**
    * A type without its nullability and field metadata, to compare a table's type with a write's:
    * nested nullability differs between writers and doesn't change the stored values
    */
  def shape(t: JSONValue): JSONValue =
    t match
      case JSONString(s) =>
        JSONString(s.toLowerCase.replaceAll("\\s+", ""))
      case o: JSONObject =>
        JSONObject(
          o.v
            .filterNot((k, _) =>
              k == "nullable" || k == "containsNull" || k == "valueContainsNull" || k == "metadata"
            )
            .map {
              case ("name", JSONString(n)) =>
                "name" -> JSONString(n.toLowerCase)
              case (k, v) =>
                k -> shape(v)
            }
        )
      case JSONArray(vs) =>
        JSONArray(vs.map(shape))
      case other =>
        other

end DeltaSchema
