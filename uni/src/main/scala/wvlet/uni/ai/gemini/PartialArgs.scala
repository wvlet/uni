package wvlet.uni.ai.gemini

import wvlet.uni.ai.Json
import wvlet.uni.ai.JsonCodec
import wvlet.uni.ai.JsonCodecException
import wvlet.uni.ai.JsonObj
import wvlet.uni.json.JSON.*

/**
  * A piece of a function call's arguments, sent when `streamFunctionCallArguments` is on
  *
  * @param jsonPath
  *   where the value goes in the arguments, such as `$.location.city` or `$.items[0]`
  * @param value
  *   a string, number, boolean, or null
  * @param willContinue
  *   whether the next piece for this path continues this string
  */
case class PartialArg(
    jsonPath: String,
    value: Option[JSONValue] = None,
    willContinue: Option[Boolean] = None
)

object PartialArg:
  private val valueKeys = Seq("stringValue", "numberValue", "boolValue", "nullValue")

  given codec: JsonCodec[PartialArg] = JsonCodec.obj(
    a =>
      Seq(
        Json.field("jsonPath", a.jsonPath),
        a.value match
          case Some(v: JSONNumber) =>
            "numberValue" -> Some(v)
          case Some(v: JSONBoolean) =>
            "boolValue" -> Some(v)
          case Some(v: JSONNull) =>
            "nullValue" -> Some(v)
          case v =>
            "stringValue" -> v
        ,
        Json.opt("willContinue", a.willContinue)
      ),
    o =>
      PartialArg(
        o.strOrEmpty("jsonPath"),
        o.fields
          .collectFirst {
            // Sent as null, or as the enum name NULL_VALUE
            case ("nullValue", _) =>
              JSONNull()
            case (k, v) if valueKeys.contains(k) =>
              v
          },
        o.opt[Boolean]("willContinue")
      )
  )

end PartialArg

/** Joins the chunks of a streamed function call, which come one call after another */
private[gemini] class FunctionCallAssembler:
  private var open: Option[Part.FunctionCall] = None
  private var args: JSONValue                 = JSONObject.empty
  private var continuing                      = Set.empty[String]

  /** Adds a chunk, and returns the calls it completes, with their whole arguments */
  def add(f: Part.FunctionCall): Seq[Part.FunctionCall] =
    val previous =
      open match
        case Some(o) if f.name.isEmpty || (f.id.isDefined && f.id == o.id) =>
          open = Some(o.copy(thoughtSignature = o.thoughtSignature.orElse(f.thoughtSignature)))
          Nil
        case o =>
          // The server went on to another call, so the open one is complete
          val done = o.toSeq.map(_ => finish())
          open = Some(f)
          done
    f.args match
      case o: JSONObject =>
        o.v.foreach((k, v) => args = FunctionCallAssembler.update(args, List(k), _ => v))
      case other =>
        args = other
    f.partialArgs.foreach(merge)
    if f.willContinue.contains(true) then
      previous
    else
      // An empty part may follow the last chunk of a call
      previous ++ Some(finish()).filter(_.name.nonEmpty)

  private def finish(): Part.FunctionCall =
    val call = open.get.copy(args = args, partialArgs = Nil, willContinue = None)
    open = None
    args = JSONObject.empty
    continuing = Set.empty
    call

  private def merge(a: PartialArg): Unit =
    a.value
      .foreach { v =>
        val append = continuing.contains(a.jsonPath)
        args = FunctionCallAssembler.update(
          args,
          FunctionCallAssembler.parsePath(a.jsonPath),
          old =>
            (old, v) match
              case (Some(JSONString(s)), JSONString(more)) if append =>
                JSONString(s + more)
              case _ =>
                v
        )
      }
    if a.willContinue.contains(true) then
      continuing += a.jsonPath
    else
      continuing -= a.jsonPath

end FunctionCallAssembler

private[gemini] object FunctionCallAssembler:

  /** The names and array indexes of a path such as `$.a['b c'][0]` */
  def parsePath(path: String): List[String | Int] =
    def unsupported = throw JsonCodecException(s"Unsupported jsonPath in partialArgs: ${path}")
    val keys        = List.newBuilder[String | Int]
    if !path.startsWith("$") then
      unsupported
    var i = 1
    while i < path.length do
      if path.charAt(i) == '.' then
        val end =
          path.indexWhere(c => c == '.' || c == '[', i + 1) match
            case -1 =>
              path.length
            case e =>
              e
        if end == i + 1 then
          unsupported
        keys += path.substring(i + 1, end)
        i = end
      else if path.startsWith("['", i) || path.startsWith("[\"", i) then
        val quote = path.charAt(i + 1)
        val key   = StringBuilder()
        i += 2
        while i < path.length && path.charAt(i) != quote do
          if path.charAt(i) == '\\' && i + 1 < path.length then
            i += 1
          key.append(path.charAt(i))
          i += 1
        if !path.startsWith(s"${quote}]", i) then
          unsupported
        keys += key.result()
        i += 2
      else
        val end   = path.indexOf(']', i)
        val index =
          if path.charAt(i) == '[' && end > i then
            path.substring(i + 1, end).toIntOption.filter(_ >= 0)
          else
            None
        keys += index.getOrElse(unsupported)
        i = end + 1
    end while
    keys.result()

  end parsePath

  /** `node` with the value at `path` replaced, creating the objects and arrays on the way */
  def update(
      node: JSONValue,
      path: List[String | Int],
      f: Option[JSONValue] => JSONValue
  ): JSONValue =
    def child(old: Option[JSONValue], rest: List[String | Int]): JSONValue =
      if rest.isEmpty then
        f(old)
      else
        update(old.getOrElse(JSONNull()), rest, f)
    path match
      case Nil =>
        f(Some(node))
      case (key: String) :: rest =>
        val fields =
          node match
            case JSONObject(v) =>
              v
            case _ =>
              Nil
        fields.indexWhere(_._1 == key) match
          case -1 =>
            JSONObject(fields :+ (key -> child(None, rest)))
          case i =>
            JSONObject(fields.updated(i, key -> child(Some(fields(i)._2), rest)))
      case (index: Int) :: rest =>
        val items =
          node match
            case JSONArray(v) =>
              v
            case _ =>
              IndexedSeq.empty
        if index < items.size then
          JSONArray(items.updated(index, child(Some(items(index)), rest)))
        else if index == items.size then
          JSONArray(items :+ child(None, rest))
        else
          throw JsonCodecException(
            s"partialArgs set the array element ${index} after only ${items.size} elements"
          )
    end match

  end update

end FunctionCallAssembler
