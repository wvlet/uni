package wvlet.uni.cloud.iceberg

import java.time.LocalDate

/**
  * An Apache Iceberg partition transform: how the partition value of a row comes from a column.
  * Every file of a table holds the rows of one partition value, and engines skip the files whose
  * value a filter can't match. Pass one to
  * [[wvlet.uni.cloud.parquet.ParquetDatasetWriteOptions.withPartitionTransform]].
  */
enum IcebergTransform:
  /** The value itself */
  case Identity

  /** The bucket of the value's hash among `buckets` (see [[IcebergBucket]]) */
  case Bucket(buckets: Int)

  /**
    * The first `width` code points of a string, or an integer rounded down to a multiple of `width`
    */
  case Truncate(width: Int)

  /** Years from 1970, of a date or a timestamp in UTC */
  case Year

  /** Months from 1970-01, of a date or a timestamp in UTC */
  case Month

  /** The date, of a date or a timestamp in UTC */
  case Day

  /** Hours from 1970-01-01T00:00, of a timestamp in UTC */
  case Hour

  /** The transform's name in a partition spec, such as `bucket[16]` */
  def name: String =
    this match
      case Bucket(n) =>
        IcebergBucket.transformName(n)
      case Truncate(w) =>
        s"truncate[${w}]"
      case other =>
        other.toString.toLowerCase

  /** The name of a partition field of `column`, as iceberg-java names it */
  private[cloud] def fieldName(column: String): String =
    this match
      case Identity =>
        column
      case Bucket(_) =>
        s"${column}_bucket"
      case Truncate(_) =>
        s"${column}_trunc"
      case other =>
        s"${column}_${other.name}"

  /** The Iceberg types of the columns that Uni partitions by this transform */
  private[cloud] def sourceTypes: Seq[String] =
    this match
      case Identity | Bucket(_) =>
        Seq("string", "int", "long", "date")
      case Truncate(_) =>
        Seq("string", "int", "long")
      case Hour =>
        IcebergTransform.TimestampTypes
      case Year | Month | Day =>
        "date" +: IcebergTransform.TimestampTypes

  /** The Iceberg type of the partition values of a column of type `source` */
  private[cloud] def resultType(source: String): String =
    this match
      case Identity | Truncate(_) =>
        source
      case Day =>
        "date"
      case _ =>
        "int"

  /**
    * The partition value of a non-null value: an Int, Long, String, or LocalDate, or for a
    * timestamp its count of units from the epoch, `unitsPerSecond` to the second
    */
  private[cloud] def of(value: Any, unitsPerSecond: Long): Any =
    this match
      case Identity =>
        value
      case Bucket(n) =>
        IcebergBucket.of(value, n)
      case Truncate(w) =>
        IcebergTransform.truncate(value, w)
      case Hour =>
        Math.floorDiv(value.asInstanceOf[Long], 3600L * unitsPerSecond).toInt
      case Year | Month | Day =>
        val day =
          value match
            case d: LocalDate =>
              d
            case t: Long =>
              LocalDate.ofEpochDay(Math.floorDiv(t, 86400L * unitsPerSecond))
            case other =>
              throw IllegalArgumentException(s"Not a date or timestamp: ${other}")
        this match
          case Year =>
            day.getYear - 1970
          case Month =>
            (day.getYear - 1970) * 12 + day.getMonthValue - 1
          case _ =>
            day

  /** A partition value as text for folder names, as iceberg-java writes it */
  private[cloud] def text(value: Any): String =
    def two(n: Int): String =
      if n < 10 then
        s"0${n}"
      else
        n.toString
    (this, value) match
      case (Year, y: Int) =>
        (1970 + y).toString
      case (Month, m: Int) =>
        s"${1970 + Math.floorDiv(m, 12)}-${two(Math.floorMod(m, 12) + 1)}"
      case (Hour, h: Int) =>
        s"${LocalDate.ofEpochDay(Math.floorDiv(h, 24).toLong)}-${two(Math.floorMod(h, 24))}"
      case _ =>
        value.toString

end IcebergTransform

object IcebergTransform:
  private val TimestampTypes = Seq("timestamp", "timestamptz", "timestamp_ns", "timestamptz_ns")

  /** The transform with this name in a partition spec, or None for one Uni doesn't compute */
  def parse(name: String): Option[IcebergTransform] =
    name match
      case "identity" =>
        Some(Identity)
      case "year" =>
        Some(Year)
      case "month" =>
        Some(Month)
      case "day" =>
        Some(Day)
      case "hour" =>
        Some(Hour)
      case s if s.startsWith("truncate[") && s.endsWith("]") =>
        s.substring(9, s.length - 1).toIntOption.filter(_ > 0).map(Truncate(_))
      case other =>
        IcebergBucket.countOf(other).map(Bucket(_))

  private def truncate(value: Any, width: Int): Any =
    value match
      case i: Int =>
        i - Math.floorMod(i, width)
      case l: Long =>
        l - Math.floorMod(l, width.toLong)
      case s: String =>
        if s.length <= width || s.codePointCount(0, s.length) <= width then
          s
        else
          s.substring(0, s.offsetByCodePoints(0, width))
      case other =>
        throw IllegalArgumentException(
          s"Uni truncates only strings, ints, and longs in Iceberg partitions: ${other}"
        )

end IcebergTransform
