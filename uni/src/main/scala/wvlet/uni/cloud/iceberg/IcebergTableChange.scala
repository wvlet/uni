package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*

/**
  * A change to an Apache Iceberg table, for [[Iceberg.alterTable]]. Each is a metadata-only change:
  * no data file is rewritten. Schema changes add a new current schema, and readers match columns by
  * field ID, so existing files read with the new schema.
  *
  * A column nested in structs, lists, and maps is named by its path, as in the Iceberg libraries:
  * `address.city`, `items.element.price` (or `items.price`), and `prices.value.amount`. Map keys
  * can't be changed.
  */
enum IcebergTableChange:
  /**
    * Adds an optional column, which reads as null in the existing files: at the top level, or as
    * the last field of the struct `parent`, or of the structs of the list or map `parent`. A
    * required column can't be added, as the existing rows have no value for it.
    */
  case AddColumn(column: ParquetColumn, parent: Option[String] = None)

  /**
    * Drops a column. One that the partition spec, the sort order, or the identifier fields use
    * can't be dropped, and neither can the last field of a struct.
    */
  case DropColumn(name: String)

  /** Renames the column at path `from` to the name `to` (not a path), keeping its field ID */
  case RenameColumn(from: String, to: String)

  /**
    * Widens a primitive column, list element, or map value as Iceberg allows: int to long, float to
    * double, and a decimal to a larger precision with the same scale
    */
  case WidenColumn(name: String, to: ParquetType.Primitive)

  /** Lets a required column, list element, or map value hold nulls */
  case MakeOptional(name: String)

  /**
    * Sets a table property, which other engines keep and Uni reads back from
    * [[ParquetDataset.tableProperties]]
    */
  case SetProperty(key: String, value: String)

  /** Removes a table property; removing one the table doesn't have is no change */
  case RemoveProperty(key: String)

end IcebergTableChange
