package wvlet.uni.cloud.parquet.writer

import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.format.TimeUnit

/**
  * How the physical values of a column compare. Both the min and max of [[ColumnStats]] and the
  * sort keys of [[DatasetSort]] follow it, so a sorted row group has the bounds its sort implies.
  */
private[writer] enum ColumnOrder:
  /** False before true */
  case Bool

  case Signed32,
    Unsigned32,
    Signed64,
    Unsigned64

  /** FLOAT and DOUBLE. NaN and signed zeros are up to the user of the order. */
  case Floating

  /** FLOAT16: a little-endian half-precision value in 2 bytes */
  case Half

  /** Bytes compared unsigned, as strings, UUIDs, and plain binary are */
  case UnsignedBytes

  /** Big-endian two's complement integers, as byte-backed decimals are */
  case SignedBytes

end ColumnOrder

private[writer] object ColumnOrder:

  /**
    * The order that the Parquet spec defines for the column's values, if any. Types are listed one
    * by one: INTERVAL, GEOMETRY, GEOGRAPHY, and INT96 have no order, and neither has an annotation
    * on a physical type or length it doesn't belong to (or one that Uni doesn't know), which
    * readers may ignore or apply as they like.
    */
  def of(p: ParquetField.Primitive): Option[ColumnOrder] =
    p.physicalType match
      case PhysicalType.BOOLEAN =>
        Option.when(p.logicalType.isEmpty)(Bool)
      case PhysicalType.FLOAT | PhysicalType.DOUBLE =>
        Option.when(p.logicalType.isEmpty)(Floating)
      case PhysicalType.INT32 =>
        p.logicalType match
          case None | Some(LogicalType.Integer(8 | 16 | 32, true)) | Some(LogicalType.Date) | Some(
                LogicalType.Time(_, TimeUnit.MILLIS)
              ) | Some(LogicalType.Decimal(_, _)) =>
            Some(Signed32)
          case Some(LogicalType.Integer(8 | 16 | 32, false)) =>
            Some(Unsigned32)
          case _ =>
            None
      case PhysicalType.INT64 =>
        p.logicalType match
          case None | Some(LogicalType.Integer(64, true)) | Some(
                LogicalType.Time(_, TimeUnit.MICROS | TimeUnit.NANOS)
              ) | Some(LogicalType.Timestamp(_, _)) | Some(LogicalType.Decimal(_, _)) =>
            Some(Signed64)
          case Some(LogicalType.Integer(64, false)) =>
            Some(Unsigned64)
          case _ =>
            None
      case PhysicalType.INT96 =>
        None
      case PhysicalType.BYTE_ARRAY =>
        p.logicalType match
          case None | Some(LogicalType.String) | Some(LogicalType.Enum) | Some(LogicalType.Json) |
              Some(LogicalType.Bson) =>
            Some(UnsignedBytes)
          case Some(LogicalType.Decimal(_, _)) =>
            Some(SignedBytes)
          case _ =>
            None
      case PhysicalType.FIXED_LEN_BYTE_ARRAY =>
        p.logicalType match
          case None =>
            Some(UnsignedBytes)
          case Some(LogicalType.Decimal(_, _)) =>
            Some(SignedBytes)
          case Some(LogicalType.Uuid) =>
            Option.when(p.typeLength == 16)(UnsignedBytes)
          case Some(LogicalType.Float16) =>
            Option.when(p.typeLength == 2)(Half)
          case _ =>
            None

end ColumnOrder
