package wvlet.uni.weaver

/**
  * Configuration for packing and unpacking values with [[Weaver]].
  *
  * @param discriminatorFieldName
  *   The field name holding the concrete type name of a sealed trait value
  * @param omitNoneFields
  *   If true, case class fields of Option type holding None are omitted when packing, instead of
  *   being written as nil (JSON null). Unpacking reads absent Option fields as None either way.
  * @param packBytesAsBinary
  *   If true, `Array[Byte]` is packed as raw MessagePack binary instead of an array of numbers.
  *   Unpacking reads both forms either way. Leave it off when producing JSON, which has no binary
  *   type.
  */
case class WeaverConfig(
    discriminatorFieldName: String = "@type",
    omitNoneFields: Boolean = false,
    packBytesAsBinary: Boolean = false
):
  def withDiscriminatorFieldName(name: String): WeaverConfig = copy(discriminatorFieldName = name)
  def withOmitNoneFields(enabled: Boolean): WeaverConfig     = copy(omitNoneFields = enabled)
  def withPackBytesAsBinary(enabled: Boolean): WeaverConfig  = copy(packBytesAsBinary = enabled)
