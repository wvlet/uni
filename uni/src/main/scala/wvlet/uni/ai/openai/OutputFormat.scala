package wvlet.uni.ai.openai

import wvlet.uni.ai.*
import wvlet.uni.json.JSON.*

/** The `json_schema` output format, which Responses and Chat Completions nest differently */
private[openai] object OutputFormat:
  private val JsonSchema = "json_schema"

  private def fieldsOf(s: LlmOutputSchema): Seq[JsonField] = Seq(
    Json.field("name", s.name.getOrElse("output")),
    Json.opt("description", s.description),
    Json.field("schema", s.schema),
    Json.opt("strict", s.strict)
  )

  private def schemaOf(o: JsonObj): Option[LlmOutputSchema] = o
    .opt[JSONValue]("schema")
    .map(LlmOutputSchema(_, o.strOpt("name"), o.strOpt("description"), o.opt[Boolean]("strict")))

  private def child(o: JsonObj, key: String): Option[JsonObj] = o
    .opt[JSONValue](key)
    .flatMap(JsonObj.unapply)

  /** Move the schema in `text.format` out of the Responses request fields */
  def takeFromText(
      fields: Map[String, JSONValue]
  ): (Option[LlmOutputSchema], Map[String, JSONValue]) =
    val text   = fields.get("text").flatMap(JsonObj.unapply)
    val schema = text
      .flatMap(child(_, "format"))
      .filter(_.strOrEmpty("type") == JsonSchema)
      .flatMap(schemaOf)
    if schema.isEmpty then
      (None, fields)
    else
      val rest = text.toSeq.flatMap(_.fields).filterNot(_._1 == "format")
      (schema, fields - "text" ++ Option.when(rest.nonEmpty)("text" -> JSONObject(rest)))

  /** The `text` field with the schema added to the request's own settings */
  def text(schema: LlmOutputSchema, own: Option[JSONValue]): JSONObject =
    val format = Json.obj((Json.field("type", JsonSchema) +: fieldsOf(schema))*)
    val rest   = own.flatMap(JsonObj.unapply).toSeq.flatMap(_.fields).filterNot(_._1 == "format")
    JSONObject(("format" -> format) +: rest)

  /** Move the schema in `response_format` out of the Chat Completions request fields */
  def takeFromResponseFormat(
      fields: Map[String, JSONValue]
  ): (Option[LlmOutputSchema], Map[String, JSONValue]) =
    val schema = fields
      .get("response_format")
      .flatMap(JsonObj.unapply)
      .filter(_.strOrEmpty("type") == JsonSchema)
      .flatMap(child(_, JsonSchema))
      .flatMap(schemaOf)
    if schema.isEmpty then
      (None, fields)
    else
      (schema, fields - "response_format")

  def responseFormat(schema: LlmOutputSchema): JSONObject = Json.obj(
    Json.field("type", JsonSchema),
    JsonSchema -> Some(Json.obj(fieldsOf(schema)*))
  )

end OutputFormat
