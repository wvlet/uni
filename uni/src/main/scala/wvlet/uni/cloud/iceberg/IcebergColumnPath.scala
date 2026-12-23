package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.json.JSON.*

/**
  * Finds and replaces columns at any depth of a table's schema JSON, by the names Iceberg gives
  * them: `address.city`, `items.element.price`, and `prices.value.amount`. As in the Iceberg
  * libraries, `element` and `value` can be left out before a struct field (`items.price`). A name
  * that has dots of its own matches first.
  */
private[iceberg] object IcebergColumnPath:

  /**
    * A step from a field to a field of its struct type, or to its type's list element or map value
    */
  enum Step:
    case Field(index: Int)
    case Element
    case Value

  import Step.*

  type Fields = IndexedSeq[JSONObject]

  def nameOf(f: JSONObject): String =
    f.get("name") match
      case Some(JSONString(s)) =>
        s
      case _ =>
        ""

  /** The way to the column `name`; None when there is none. Map keys can't be named. */
  def find(fields: Fields, name: String): Option[List[Step]] =
    fields.indexWhere(nameOf(_) == name) match
      case -1 =>
        fields
          .indices
          .filter(i => name.startsWith(s"${nameOf(fields(i))}."))
          .sortBy(i => -nameOf(fields(i)).length)
          .iterator
          .flatMap(i =>
            findInType(typeOf(fields(i)), name.substring(nameOf(fields(i)).length + 1)).map(
              Field(i) :: _
            )
          )
          .nextOption()
      case i =>
        Some(List(Field(i)))

  private def findInType(tpe: JSONValue, name: String): Option[List[Step]] =
    tpe match
      case t: JSONObject if isType(t, "struct") =>
        find(fieldsOf(t), name)
      case t: JSONObject if isType(t, "list") =>
        through(t, "element", Element, name)
      case t: JSONObject if isType(t, "map") =>
        // The key comes before a value's field of that name, which is `value.key`
        if name == "key" || name.startsWith("key.") then
          throw ParquetException(s"Iceberg can't change map keys: ${name}")
        through(t, "value", Value, name)
      case _ =>
        None

  private def through(t: JSONObject, label: String, step: Step, name: String): Option[List[Step]] =
    val inner = t.get(label).getOrElse(JSONNull())
    if name == label then
      Some(List(step))
    else
      val named =
        if name.startsWith(s"${label}.") then
          findInType(inner, name.substring(label.length + 1))
        else
          None
      named
        .orElse(
          inner match
            case s: JSONObject if isType(s, "struct") =>
              findInType(s, name)
            case _ =>
              None
        )
        .map(step :: _)

  /** The full names of all columns, nested ones included */
  def names(fields: Fields, prefix: String = ""): Seq[String] = fields.flatMap { f =>
    val name = s"${prefix}${nameOf(f)}"
    name +: namesInType(typeOf(f), name)
  }

  private def namesInType(tpe: JSONValue, name: String): Seq[String] =
    def inner(t: JSONObject, label: String): Seq[String] =
      s"${name}.${label}" +: namesInType(t.get(label).getOrElse(JSONNull()), s"${name}.${label}")
    tpe match
      case t: JSONObject if isType(t, "struct") =>
        names(fieldsOf(t), s"${name}.")
      case t: JSONObject if isType(t, "list") =>
        inner(t, "element")
      case t: JSONObject if isType(t, "map") =>
        inner(t, "key") ++ inner(t, "value")
      case _ =>
        Seq.empty

  /** The column at `path`: a field's JSON, also for a list element or a map value */
  def get(fields: Fields, path: List[Step]): JSONObject =
    var found: JSONObject = null
    replace(fields, path) { f =>
      found = f
      Some(f)
    }
    found

  /** The fields beside the one at `path`, itself included */
  def siblings(fields: Fields, path: List[Step]): Fields =
    path.init match
      case Nil =>
        fields
      case parent =>
        structOf(get(fields, parent)).getOrElse(IndexedSeq.empty)

  /** The fields of a column whose type is a struct */
  def structOf(f: JSONObject): Option[Fields] = Some(typeOf(f)).collect {
    case t: JSONObject if isType(t, "struct") =>
      fieldsOf(t)
  }

  /** The way to the structs in a column: the column itself, or its list elements or map values */
  def structPath(fields: Fields, path: List[Step]): Option[List[Step]] =
    val inner =
      typeOf(get(fields, path)) match
        case t: JSONObject if isType(t, "list") =>
          path :+ Element
        case t: JSONObject if isType(t, "map") =>
          path :+ Value
        case _ =>
          path
    Option.when(structOf(get(fields, inner)).isDefined)(inner)

  /** The fields with the column at `path` replaced by the result of `f`, or left out for None */
  def replace(fields: Fields, path: List[Step])(f: JSONObject => Option[JSONObject]): Fields =
    path match
      case Field(i) :: Nil =>
        fields.take(i) ++ f(fields(i)) ++ fields.drop(i + 1)
      case Field(i) :: rest =>
        fields.updated(i, withType(fields(i), replaceInType(typeOf(fields(i)), rest)(f)))
      case _ =>
        throw IllegalArgumentException(s"Not a path from a struct: ${path}")

  private def replaceInType(tpe: JSONValue, path: List[Step])(
      f: JSONObject => Option[JSONObject]
  ): JSONValue =
    (tpe, path) match
      case (t: JSONObject, Field(_) :: _) =>
        updated(t, "fields", JSONArray(replace(fieldsOf(t), path)(f)))
      case (t: JSONObject, step :: rest) =>
        val label =
          if step == Element then
            "element"
          else
            "value"
        if rest.nonEmpty then
          updated(t, label, replaceInType(t.get(label).get, rest)(f))
        else
          val inner = JSONObject(
            Seq(
              "id"       -> t.get(s"${label}-id").getOrElse(JSONNull()),
              "name"     -> JSONString(label),
              "required" -> t.get(s"${label}-required").getOrElse(JSONBoolean(false)),
              "type"     -> t.get(label).getOrElse(JSONNull())
            )
          )
          f(inner) match
            case Some(changed) =>
              updated(
                updated(t, label, typeOf(changed)),
                s"${label}-required",
                changed.get("required").getOrElse(JSONBoolean(false))
              )
            case None =>
              throw ParquetException(s"Can't drop the ${label} of a list or map")
      case _ =>
        throw IllegalArgumentException(s"No ${path} in ${tpe}")

  def withType(f: JSONObject, tpe: JSONValue): JSONObject = updated(f, "type", tpe)

  /** The object with the value of a key it has replaced */
  def updated(o: JSONObject, key: String, v: JSONValue): JSONObject = JSONObject(
    o.v
      .map((k, x) =>
        if k == key then
          k -> v
        else
          k -> x
      )
  )

  private def typeOf(f: JSONObject): JSONValue = f.get("type").getOrElse(JSONNull())

  private def isType(t: JSONObject, name: String): Boolean = t
    .get("type")
    .contains(JSONString(name))

  private def fieldsOf(struct: JSONObject): Fields =
    struct.get("fields") match
      case Some(JSONArray(vs)) =>
        vs.collect { case o: JSONObject =>
          o
        }
      case _ =>
        IndexedSeq.empty

end IcebergColumnPath
