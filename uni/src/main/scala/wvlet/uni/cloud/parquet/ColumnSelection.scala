package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ColumnVector.StructColumn
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType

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
          .find(!isStruct(_))
          .foreach { f =>
            throw IllegalArgumentException(
              s"Column ${name} in ${where} is inside ${f.name}, which is not a struct. Select ${c
                  .head
                  .name} instead"
            )
          }
        c

  private def isStruct(f: ParquetField): Boolean =
    f match
      case g: ParquetField.Group if !g.isRepeated =>
        g.logicalType match
          case Some(LogicalType.List | LogicalType.Map | LogicalType.Variant) =>
            false
          case _ =>
            true
      case _ =>
        false

  /** The name to read a filter's column by: a VARIANT is read whole for a filter on a part of it */
  def filterColumn(schema: ParquetSchema, name: String): String =
    ParquetFilter.resolve(schema, name) match
      case Some(chain) if chain.size > 1 =>
        val structs = chain.takeWhile(isStruct).size
        chain.take(structs + 1).map(_.name).mkString(".")
      case _ =>
        name

  /**
    * The names to read selected columns by in a file, which may lack some of them. For a struct
    * that has none of the selected fields, one leaf of the struct, which tells the rows where the
    * struct is null.
    */
  def namesInFile(file: ParquetSchema, names: Seq[String]): Seq[String] =
    val (found, missing) = names.partition(ParquetFilter.resolve(file, _).isDefined)
    val structs          = missing.flatMap(parent(file, _)).distinct
    structs.foldLeft(found) { (acc, s) =>
      if acc.exists(n => n == s || n.startsWith(s"${s}.")) then
        acc
      else
        acc :+ nullsOf(file, s)
    }

  /** The deepest struct on the way to a missing field that the file has */
  private def parent(file: ParquetSchema, name: String): Option[String] =
    name.lastIndexOf('.') match
      case -1 =>
        None
      case i =>
        val p = name.substring(0, i)
        ParquetFilter.resolve(file, p) match
          case Some(chain) if chain.forall(isStruct) =>
            Some(p)
          case Some(_) =>
            None
          case None =>
            parent(file, p)

  /** A leaf of the struct to read for its nulls, or the struct when it only has lists and maps */
  private def nullsOf(file: ParquetSchema, struct: String): String =
    def leaves(f: ParquetField, path: String): Seq[(String, PhysicalType)] =
      f match
        case p: ParquetField.Primitive if !p.isRepeated =>
          Seq(path -> p.physicalType)
        case g: ParquetField.Group if isStruct(g) =>
          g.children.flatMap(c => leaves(c, s"${path}.${c.name}"))
        case _ =>
          Seq.empty
    ParquetFilter
      .resolve(file, struct)
      .toSeq
      .flatMap(chain => leaves(chain.last, struct))
      // A field's name may hold a dot
      .filter((n, _) => ParquetFilter.resolve(file, n).isDefined)
      .sortBy((_, t) => t == PhysicalType.BYTE_ARRAY)
      .headOption
      .map(_._1)
      .getOrElse(struct)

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

  /**
    * The vector with only the struct fields that `f`, a selection from its field, has. A VARIANT
    * stays whole: files shred it into different fields.
    */
  def prune(v: ColumnVector, f: ParquetField): ColumnVector =
    (v, v.field, f) match
      case (s: StructColumn, sf: ParquetField.Group, g: ParquetField.Group) if !s.isVariant =>
        val children = g.children.flatMap(c => s.child(c.name).map(prune(_, c)))
        if children.size == s.children.size && children.zip(s.children).forall(_ eq _) then
          s
        else
          StructColumn(sf.copy(children = children.map(_.field)), s.size, children, s.nulls)
      case _ =>
        v

end ColumnSelection
