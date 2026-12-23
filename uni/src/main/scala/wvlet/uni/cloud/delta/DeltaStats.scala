package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.format.TimeUnit
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*

import java.nio.charset.StandardCharsets
import java.time.LocalDate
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

  /** The file's statistics of these columns; None when it has none a filter on them can use */
  def of(path: String, names: Set[String]): Option[DatasetFile.Stats] =
    val wanted = fields.collect {
      case p: ParquetField.Primitive if names.contains(p.name) =>
        p
    }
    if wanted.isEmpty then
      None
    else
      stats
        .get(path)
        .flatMap { json =>
          attempt(
            JSON.parse(json) match
              case o: JSONObject =>
                integer(o.get("numRecords"))
                  .filter(_ >= 0)
                  .map(n => DatasetFile.Stats(n, columnsOf(o, wanted)))
              case _ =>
                None
          )
        }

  private def columnsOf(
      o: JSONObject,
      wanted: IndexedSeq[ParquetField.Primitive]
  ): Map[String, DatasetFile.ColumnStats] =
    def value(section: String, key: String): Option[JSONValue] = o
      .get(section)
      .collect { case s: JSONObject =>
        s
      }
      .flatMap(_.get(key))
    wanted
      .map { p =>
        val key = columns.root.byName.get(p.name).fold(p.name)(_.physicalName)
        p.name ->
          DatasetFile.ColumnStats(
            value("minValues", key).flatMap(v => attempt(bound(p, v, upper = false))),
            value("maxValues", key).flatMap(v => attempt(bound(p, v, upper = true))),
            integer(value("nullCount", key))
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
    """(\d{4}-\d{2}-\d{2})[T ](\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?(?:(Z)|([+-])(\d{2}):(\d{2}))?"""
      .r

  /** None for text that doesn't parse, or a value out of range */
  private def attempt[A](body: => Option[A]): Option[A] =
    try
      body
    catch
      case NonFatal(_) =>
        None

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
  // Without LocalDateTime and ZoneOffset, which Uni's Scala.js build doesn't have
  private def micros(s: String, utc: Boolean): Option[Long] =
    s match
      case Timestamp(date, hour, minute, second, fraction, z, sign, zoneHour, zoneMinute)
          if (z != null || sign != null) == utc && hour.toInt < 24 && minute.toInt < 60 &&
            second.toInt < 60 &&
            (sign == null || zoneHour.toInt <= 18 && zoneMinute.toInt < 60) =>
        val zone =
          if sign == null then
            0
          else
            val seconds = zoneHour.toInt * 3600 + zoneMinute.toInt * 60
            if sign == "-" then
              -seconds
            else
              seconds
        val seconds =
          LocalDate.parse(date).toEpochDay * 86400L + hour.toInt * 3600 + minute.toInt * 60 +
            second.toInt - zone
        val micros =
          if fraction == null then
            0
          else
            fraction.padTo(6, '0').take(6).toInt
        // A four-digit year can't overflow
        Some(seconds * 1000000L + micros)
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
