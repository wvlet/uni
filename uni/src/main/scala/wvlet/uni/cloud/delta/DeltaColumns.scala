package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.*
import wvlet.uni.json.JSON.*

/**
  * How the columns of a Delta table's data files map to the table's, at any depth. Without column
  * mapping, files use the table's names. With it, they use physical names that never change (mode
  * `name`) or are matched by field ID (mode `id`). A writer may have used another case for a name,
  * also before column mapping was turned on, which keeps the names of that time as physical names.
  */
private[cloud] final class DeltaColumns(val mode: DeltaColumns.Mode, val root: DeltaColumns.Struct):
  import DeltaColumns.*

  /**
    * The table's name of a file's column among the fields of `struct`, and what is below it. A
    * column the table doesn't have gets a name no column has when columns are mapped, since its own
    * may be that of another column.
    */
  def find(f: ParquetField, struct: Node): (String, Node) =
    val found =
      struct match
        case s: Struct =>
          mode match
            // Without mapping, the physical names are the table's names
            case Mode.None | Mode.Name =>
              s.byPhysicalName.get(f.name).orElse(s.byLowerCase.get(f.name.toLowerCase))
            case Mode.Id =>
              f.fieldId.flatMap(s.byId.get)
        case _ =>
          None
    found match
      case Some(c) =>
        (c.name, c.node)
      case None if mode == Mode.None =>
        (f.name, Leaf)
      case None =>
        (s"\u0000unmapped-${f.name}", Leaf)

end DeltaColumns

private[cloud] object DeltaColumns:
  enum Mode:
    case None,
      Name,
      Id

  /** A type of the Delta schema, with the fields below it */
  sealed trait Node:
    /** What is below a list's `element`, or a map's `key` or `value` */
    def inner(name: String): Node = Leaf

  case object Leaf extends Node

  final class Collection(parts: Map[String, Node]) extends Node:
    override def inner(name: String): Node = parts.getOrElse(name, Leaf)

  final class Struct(val fields: IndexedSeq[Field]) extends Node:
    lazy val byName: Map[String, Field]      = fields.map(f => f.name -> f).toMap
    lazy val byLowerCase: Map[String, Field] =
      fields.map(f => f.physicalName.toLowerCase -> f).toMap

    lazy val byPhysicalName: Map[String, Field] = fields.map(f => f.physicalName -> f).toMap
    lazy val byId: Map[Int, Field]              = fields.flatMap(f => f.id.map(_ -> f)).toMap

  final case class Field(name: String, physicalName: String, id: Option[Int], node: Node)

  def of(schema: JSONObject, mode: Mode): DeltaColumns = DeltaColumns(mode, struct(schema, mode))

  private def struct(o: JSONObject, mode: Mode): Struct =
    val fields =
      o.get("fields") match
        case Some(JSONArray(fs)) =>
          fs.collect { case f: JSONObject =>
              val metadata = f
                .get("metadata")
                .collect { case m: JSONObject =>
                  m
                }
              val name = string(f, "name").getOrElse("")
              Field(
                name,
                metadata
                  .filter(_ => mode != Mode.None)
                  .flatMap(string(_, "delta.columnMapping.physicalName"))
                  .getOrElse(name),
                metadata
                  .flatMap(_.get("delta.columnMapping.id"))
                  .collect { case JSONLong(id) =>
                    id.toInt
                  },
                f.get("type").fold(Leaf)(node(_, mode))
              )
            }
            .toIndexedSeq
        case _ =>
          IndexedSeq.empty
    Struct(fields)

  private def node(t: JSONValue, mode: Mode): Node =
    t match
      case o: JSONObject =>
        def part(key: String): Node = o.get(key).fold(Leaf)(node(_, mode))
        string(o, "type") match
          case Some("struct") =>
            struct(o, mode)
          case Some("array") =>
            Collection(Map("element" -> part("elementType")))
          case Some("map") =>
            Collection(Map("key" -> part("keyType"), "value" -> part("valueType")))
          case _ =>
            Leaf
      case _ =>
        Leaf

  private def string(o: JSONObject, key: String): Option[String] = o
    .get(key)
    .collect { case JSONString(s) =>
      s
    }

end DeltaColumns
