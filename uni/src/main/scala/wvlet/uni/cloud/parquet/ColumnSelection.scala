package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ColumnVector.StructColumn
import wvlet.uni.cloud.parquet.format.LogicalType

/**
  * The columns a read returns for the names in [[ParquetReadOptions.columns]]. A name is a
  * top-level field, or else a dotted path to a field inside structs, as in a [[ParquetFilter]].
  * Paths into one struct give the struct once, at the first of them, with only the named fields in
  * schema order.
  */
private[parquet] object ColumnSelection:

  /** The fields `names` select. `where` names the file or dataset in errors. */
  def fields(schema: ParquetSchema, names: Seq[String], where: String): IndexedSeq[ParquetField] =
    val chains  = names.map(chain(schema, _, where))
    val whole   = chains.filter(_.size == 1).map(_.head.name).toSet
    val out     = IndexedSeq.newBuilder[ParquetField]
    val structs = scala.collection.mutable.Set.empty[String]
    val emitted = scala.collection.mutable.Set.empty[String]
    chains.foreach { c =>
      val top = c.head
      if c.size == 1 then
        if !structs.contains(top.name) then
          out += top
      else if !emitted.contains(top.name) then
        structs += top.name
        if whole.contains(top.name) then
          out += top
        else
          val paths = chains.filter(_.head.name == top.name).map(_.tail.map(_.name))
          out += only(top, paths)
      emitted += top.name
    }
    out.result()

  private def chain(schema: ParquetSchema, name: String, where: String): Seq[ParquetField] =
    ParquetFilter.resolve(schema, name) match
      case None =>
        throw IllegalArgumentException(
          s"No column named ${name} in ${where}. Columns: ${schema
              .fields
              .map(_.name)
              .mkString(", ")}"
        )
      case Some(c) =>
        c.init
          .find(f => f.isRepeated || !isStruct(f))
          .foreach { f =>
            throw IllegalArgumentException(
              s"Column ${name} in ${where} is inside ${f.name}, which is not a struct. Select ${c
                  .head
                  .name} instead"
            )
          }
        c

  private def isStruct(f: ParquetField): Boolean =
    f.logicalType match
      case Some(LogicalType.List | LogicalType.Map | LogicalType.Variant) =>
        false
      case _ =>
        true

  /** The field with only the fields at these paths below it */
  private def only(f: ParquetField, paths: Seq[Seq[String]]): ParquetField =
    f match
      case g: ParquetField.Group if !paths.exists(_.isEmpty) =>
        g.copy(children =
          g.children
            .flatMap { c =>
              val below = paths.filter(_.head == c.name).map(_.tail)
              Option.when(below.nonEmpty)(only(c, below))
            }
        )
      case _ =>
        f

  /** The vector with only the struct fields that `f`, a selection from its field, has */
  def prune(v: ColumnVector, f: ParquetField): ColumnVector =
    (v, v.field, f) match
      case (s: StructColumn, sf: ParquetField.Group, g: ParquetField.Group) =>
        val children = g.children.flatMap(c => s.child(c.name).map(prune(_, c)))
        if children.size == s.children.size && children.zip(s.children).forall(_ eq _) then
          s
        else
          StructColumn(sf.copy(children = children.map(_.field)), s.size, children, s.nulls)
      case _ =>
        v

end ColumnSelection
