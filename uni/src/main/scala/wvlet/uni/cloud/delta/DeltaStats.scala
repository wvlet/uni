package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.format.TimeUnit
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*

import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import scala.util.control.NonFatal

/**
  * The `stats` JSON that a Delta log records for each data file, as statistics a filter can skip
  * files by. A value that is missing, doesn't parse, or isn't sure to bound the column is left out,
  * so that it never skips a file with matching rows.
  *
  * @param columns
  *   the table's top-level columns, whose statistics are under their physical names
  * @param stats
  *   the JSON of each file, by the file's resolved path. It is parsed only for reads with a filter
  */
private[cloud] final class DeltaStats(
    fields: IndexedSeq[ParquetField],
    columns: DeltaColumns,
    stats: Map[String, String]
):
  import DeltaStats.*

  def of(path: String): Option[DatasetFile.Stats] = stats
    .get(path)
    .flatMap { json =>
      try
        JSON.parse(json) match
          case o: JSONObject =>
            integer(o.get("numRecords")).filter(_ >= 0).map(n => DatasetFile.Stats(n, columnsOf(o)))
          case _ =>
            None
      catch
        case NonFatal(_) =>
          None
    }

  private def columnsOf(o: JSONObject): Map[String, DatasetFile.ColumnStats] =
    def section(name: String): Map[String, JSONValue] =
      o.get(name) match
        case Some(JSONObject(kvs)) =>
          kvs.toMap
        case _ =>
          Map.empty
    val mins  = section("minValues")
    val maxes = section("maxValues")
    val nulls = section("nullCount")
    fields
      .collect { case p: ParquetField.Primitive =>
        val key = columns.root.byName.get(p.name).fold(p.name)(_.physicalName)
        p.name ->
          DatasetFile.ColumnStats(
            mins.get(key).flatMap(bound(p, _, upper = false)),
            maxes.get(key).flatMap(bound(p, _, upper = true)),
            integer(nulls.get(key))
          )
      }
      .toMap

end DeltaStats

private[cloud] object DeltaStats:
  /** Spark cuts longer strings to this many characters (code points) */
  private val StringPrefix = 32

  /** What some writers append to a cut max, though characters beyond U+FFFF sort above it */
  private val TieBreaker = '\uFFFD'

  private val Timestamp =
    """(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?)(Z|[+-]\d{2}:\d{2})?""".r

  private def integer(v: Option[JSONValue]): Option[Long] = v.collect { case JSONLong(n) =>
    n
  }

  /**
    * A bound in the PLAIN encoding of the column. Floating-point and decimal bounds are left out: a
    * float's may ignore NaN, and a decimal's may have lost digits as a JSON number.
    */
  private def bound(p: ParquetField.Primitive, v: JSONValue, upper: Boolean): Option[Array[Byte]] =
    (p.physicalType, p.logicalType, v) match
      case (PhysicalType.INT32, None | Some(LogicalType.Integer(_, true)), JSONLong(n))
          if n.isValidInt =>
        Some(littleEndian(n, 4))
      case (PhysicalType.INT64, None | Some(LogicalType.Integer(_, true)), JSONLong(n)) =>
        Some(littleEndian(n, 8))
      case (PhysicalType.INT32, Some(LogicalType.Date), JSONString(s)) =>
        Some(littleEndian(LocalDate.parse(s).toEpochDay, 4))
      case (PhysicalType.INT64, Some(LogicalType.Timestamp(utc, TimeUnit.MICROS)), JSONString(s)) =>
        micros(s, utc).map { t =>
          // Writers cut timestamps to milliseconds, so the max may be up to 999 microseconds higher
          littleEndian(
            if upper then
              Math.addExact(t, 999L)
            else
              t
            ,
            8
          )
        }
      case (PhysicalType.BYTE_ARRAY, Some(LogicalType.String), JSONString(s)) =>
        Some(
          if upper then
            upperBytes(s)
          else
            s.getBytes(StandardCharsets.UTF_8)
        )
      case _ =>
        None

  /** Epoch microseconds, or None when only one of the column and the text has a time zone */
  private def micros(s: String, utc: Boolean): Option[Long] =
    s match
      case Timestamp(date, time, zone) if (zone != null) == utc =>
        val offset =
          if zone == null then
            ZoneOffset.UTC
          else
            ZoneOffset.of(zone)
        val t = LocalDateTime.parse(s"${date}T${time}").toInstant(offset)
        Some(
          Math.addExact(Math.multiplyExact(t.getEpochSecond, 1000000L), (t.getNano / 1000).toLong)
        )
      case _ =>
        None

  /** Bytes at or above every string that a max cut to `s` stands for: no UTF-8 string has 0xFF */
  private def upperBytes(s: String): Array[Byte] =
    val prefix =
      if s.endsWith(TieBreaker.toString) then
        s.substring(0, s.length - 1)
      else
        s
    val bytes = prefix.getBytes(StandardCharsets.UTF_8)
    if prefix.length < s.length || s.codePointCount(0, s.length) >= StringPrefix then
      bytes :+ 0xff.toByte
    else
      bytes

  private def littleEndian(v: Long, size: Int): Array[Byte] =
    Array.tabulate(size)(i => (v >>> (8 * i)).toByte)

end DeltaStats
