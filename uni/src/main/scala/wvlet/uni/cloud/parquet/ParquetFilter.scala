package wvlet.uni.cloud.parquet

import wvlet.uni.io.codec.Bytes
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.cloud.parquet.io.ByteReader
import wvlet.uni.cloud.parquet.writer.ColumnStats
import wvlet.uni.util.BigNumberText
import wvlet.uni.weaver.codec.PrimitiveWeaver

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import scala.annotation.targetName

/**
  * A predicate on columns, used two ways:
  *
  *   - [[ParquetReadOptions.withFilter]] returns exactly the rows that match. It also skips files
  *     by partition values and row groups by statistics.
  *   - [[ParquetReadOptions.withRowGroupFilter]] only skips row groups (and dataset files) that
  *     can't match. Rows inside the row groups that are read come back unchanged.
  *
  * Comparisons follow SQL: a comparison with a null value is unknown, and a row is kept only when
  * the whole predicate is true. The negation of unknown is unknown too, so `!(col("x") === 1)`
  * drops the rows whose x is null. Floating-point values follow IEEE 754, so NaN matches no
  * comparison (and matches a negated one), and -0.0 equals 0.0. A dotted name such as
  * `address.city` names a field inside structs; a top-level column with that exact name wins.
  *
  * {{{
  * import wvlet.uni.cloud.parquet.ParquetFilter.*
  * val f = col("ts") >= Instant.parse("2026-01-01T00:00:00Z") && col("country") === "JP"
  * // Set membership on an integer or DATE column, such as a join's build keys
  * val g = col("store_id").isIn(3L, 4L, 10L)
  * val h = !col("country").isIn("JP", "US")
  * }}}
  */
enum ParquetFilter:
  case Compare(column: String, op: ParquetFilter.Op, value: Any)
  case IsNull(column: String)
  case IsNotNull(column: String)

  /**
    * The rows whose value of an integer or DATE column (as epoch days) the set accepts. A null
    * value is unknown, so its row isn't kept.
    */
  case In(column: String, values: ParquetFilter.IntegerSet)

  /**
    * The rows whose value equals one of these literals, each converted as [[Compare]] converts one.
    * A null value is unknown, even for an empty list, and a null literal is an error.
    */
  case OneOf(column: String, values: Seq[Any])
  case And(left: ParquetFilter, right: ParquetFilter)
  case Or(left: ParquetFilter, right: ParquetFilter)

  /** The rows the filter finds false: not those it finds unknown because of a null value */
  case Not(filter: ParquetFilter)

  def unary_! : ParquetFilter                 = Not(this)
  def &&(other: ParquetFilter): ParquetFilter = And(this, other)
  def ||(other: ParquetFilter): ParquetFilter = Or(this, other)

  /** The column names this filter refers to, in order of appearance */
  def columnNames: Seq[String] =
    this match
      case Compare(c, _, _) =>
        Seq(c)
      case IsNull(c) =>
        Seq(c)
      case IsNotNull(c) =>
        Seq(c)
      case In(c, _) =>
        Seq(c)
      case OneOf(c, _) =>
        Seq(c)
      case Not(f) =>
        f.columnNames
      case And(a, b) =>
        (a.columnNames ++ b.columnNames).distinct
      case Or(a, b) =>
        (a.columnNames ++ b.columnNames).distinct

end ParquetFilter

object ParquetFilter:
  enum Op:
    case Eq,
      Lt,
      LtEq,
      Gt,
      GtEq

  /** Builds comparisons: `col("x") > 10` */
  final class Column(name: String):
    def ===(v: Any): ParquetFilter = Compare(name, Op.Eq, v)
    def <(v: Any): ParquetFilter   = Compare(name, Op.Lt, v)
    def <=(v: Any): ParquetFilter  = Compare(name, Op.LtEq, v)
    def >(v: Any): ParquetFilter   = Compare(name, Op.Gt, v)
    def >=(v: Any): ParquetFilter  = Compare(name, Op.GtEq, v)
    def isNull: ParquetFilter      = IsNull(name)
    def isNotNull: ParquetFilter   = IsNotNull(name)

    /** The value is one of these integers (epoch days for a DATE column) */
    def isIn(values: Long*): ParquetFilter = In(name, IntegerSet.of(values))

    /** The value is one of these integers (epoch days for a DATE column) */
    def isIn(values: Iterable[Long]): ParquetFilter = In(name, IntegerSet.of(values))

    /** The set accepts the value, such as a join's bitmap or Bloom filter over its build keys */
    def isIn(set: IntegerSet): ParquetFilter = In(name, set)

    /** The value is one of these strings */
    def isIn(first: String, rest: String*): ParquetFilter = OneOf(name, first +: rest)

    /** The value equals one of these literals, of any type `===` takes for the column */
    @targetName("isInLiterals")
    def isIn(values: Iterable[Any]): ParquetFilter = OneOf(name, values.toSeq)

  def col(name: String): Column = Column(name)

  /**
    * A set of Long values for [[ParquetFilter.In]], tested against an INT32, INT64, or DATE (epoch
    * days) column. Implement it to hand over a predicate without copying it, such as a hash join's
    * bitmap or Bloom filter over its build keys. A set may accept values it doesn't hold (a Bloom
    * filter's false positives); a filter then keeps the rows the set accepts. Negate only an exact
    * set: `!col("x").isIn(set)` drops the rows of a false positive.
    *
    * Scans call `contains` from several threads at once, so it must not change state.
    */
  trait IntegerSet:
    /** Whether the set accepts v. Called once per row, so keep it cheap. */
    def contains(v: Long): Boolean

    /** No accepted value is below this. Long.MaxValue with max = Long.MinValue for an empty set. */
    def min: Long

    /** No accepted value is above this */
    def max: Long

    /**
      * False only when no value in [lo, hi] is accepted, which skips a row group whose statistics
      * lie in that range. The default checks that [lo, hi] overlaps [min, max].
      */
    def mayIntersect(lo: Long, hi: Long): Boolean = lo <= max && hi >= min

  object IntegerSet:
    /** An exact set of these values: a bitmap when they are dense, a hash table otherwise */
    def of(values: Iterable[Long]): IntegerSet = SortedIntegerSet(values.toArray.sorted.distinct)

    /** Values spanning up to this many bits per value use a bitmap */
    private[parquet] final val BitmapBitsPerValue = 64L

    /** Spans up to this many values always use a bitmap (8 KB) */
    private[parquet] final val SmallBitmapSpan = 64L * 1024

  /** An exact set over sorted distinct values */
  private[parquet] final class SortedIntegerSet(sorted: Array[Long]) extends IntegerSet:
    val min: Long =
      if sorted.isEmpty then
        Long.MaxValue
      else
        sorted(0)

    val max: Long =
      if sorted.isEmpty then
        Long.MinValue
      else
        sorted(sorted.length - 1)

    // A bitmap over [min, max] when it is small enough; a linear-probing hash table otherwise
    private val bitmap: Array[Long] =
      if sorted.isEmpty then
        null
      else
        // Negative when the span overflows a Long; such sets use the hash table
        val span = max - min
        if span >= 0 &&
          span < math.max(IntegerSet.SmallBitmapSpan, IntegerSet.BitmapBitsPerValue * sorted.length)
        then
          val b = new Array[Long]((span >>> 6).toInt + 1)
          var i = 0
          while i < sorted.length do
            val d = sorted(i) - min
            b((d >>> 6).toInt) |= 1L << d
            i += 1
          b
        else
          null

    private val (table, mask, hasZero) =
      if bitmap != null || sorted.isEmpty then
        (null: Array[Long], 0, false)
      else
        // 0 marks an empty slot, so the value 0 is kept aside
        val cap = Integer.highestOneBit(math.max(4, sorted.length * 2) * 2 - 1)
        val t   = new Array[Long](cap)
        var z   = false
        var i   = 0
        while i < sorted.length do
          val v = sorted(i)
          if v == 0L then
            z = true
          else
            var h = SortedIntegerSet.slot(v, cap - 1)
            while t(h) != 0L do
              h = (h + 1) & (cap - 1)
            t(h) = v
          i += 1
        (t, cap - 1, z)

    def contains(v: Long): Boolean =
      if bitmap != null then
        v >= min && v <= max && {
          val d = v - min
          (bitmap((d >>> 6).toInt) & (1L << d)) != 0
        }
      else if table == null then
        false
      else if v == 0L then
        hasZero
      else
        var h     = SortedIntegerSet.slot(v, mask)
        var found = false
        var e     = table(h)
        while !found && e != 0L do
          if e == v then
            found = true
          else
            h = (h + 1) & mask
            e = table(h)
        found

    override def mayIntersect(lo: Long, hi: Long): Boolean =
      // The first value at or above lo, if any, must be at most hi
      var l = 0
      var r = sorted.length
      while l < r do
        val m = (l + r) >>> 1
        if sorted(m) < lo then
          l = m + 1
        else
          r = m
      l < sorted.length && sorted(l) <= hi

    override def toString: String =
      if sorted.length <= 8 then
        sorted.mkString("{", ", ", "}")
      else
        s"{${sorted.take(8).mkString(", ")}, ... (${sorted.length} values)}"

  end SortedIntegerSet

  private[parquet] object SortedIntegerSet:
    inline def slot(v: Long, mask: Int): Int =
      val h = v * 0x9e3779b97f4a7c15L
      (h ^ (h >>> 32)).toInt & mask

  private[parquet] def both(a: Option[ParquetFilter], b: Option[ParquetFilter]) =
    (a, b) match
      case (Some(x), Some(y)) =>
        Some(And(x, y))
      case _ =>
        a.orElse(b)

  /**
    * The same filter with each negation moved down to a leaf, by De Morgan's laws, which hold in
    * three-valued logic. Only a [[Compare]], [[In]], or [[OneOf]] is left under a [[Not]], so what
    * evaluates a filter never negates an answer such as "may match" or "is not true".
    */
  private[parquet] def normalize(f: ParquetFilter, negated: Boolean = false): ParquetFilter =
    f match
      case Not(x) =>
        normalize(x, !negated)
      case And(a, b) =>
        val (x, y) = (normalize(a, negated), normalize(b, negated))
        if negated then
          Or(x, y)
        else
          And(x, y)
      case Or(a, b) =>
        val (x, y) = (normalize(a, negated), normalize(b, negated))
        if negated then
          And(x, y)
        else
          Or(x, y)
      case IsNull(c) if negated =>
        IsNotNull(c)
      case IsNotNull(c) if negated =>
        IsNull(c)
      case leaf if negated =>
        Not(leaf)
      case leaf =>
        leaf

  /** The filters whose conjunction `f` is, normalized, in order */
  private[parquet] def conjuncts(f: ParquetFilter): Seq[ParquetFilter] =
    val out                           = Vector.newBuilder[ParquetFilter]
    def split(f: ParquetFilter): Unit =
      f match
        case And(a, b) =>
          split(a)
          split(b)
        case other =>
          out += other
    split(normalize(f))
    out.result()

  /** The conjunction of the filters, None for none, as a tree of logarithmic depth */
  private[parquet] def conjunction(fs: Seq[ParquetFilter]): Option[ParquetFilter] =
    fs.size match
      case 0 =>
        None
      case 1 =>
        Some(fs.head)
      case n =>
        val (a, b) = fs.splitAt(n / 2)
        both(conjunction(a), conjunction(b))

  /** The operator true exactly where `op` is false, for values in a total order; Eq has none */
  private def opposite(op: Op): Option[Op] =
    op match
      case Op.Eq =>
        None
      case Op.Lt =>
        Some(Op.GtEq)
      case Op.LtEq =>
        Some(Op.Gt)
      case Op.Gt =>
        Some(Op.LtEq)
      case Op.GtEq =>
        Some(Op.Lt)

  // ---- Columns ----

  /**
    * The fields from the top-level column down to the one a filter names: an exact top-level name
    * first, then a dotted path through groups
    */
  private[parquet] def resolve(schema: ParquetSchema, name: String): Option[Seq[ParquetField]] =
    schema.field(name) match
      case Some(f) =>
        Some(Seq(f))
      case None if name.contains('.') =>
        val segments = name.split('.').toSeq
        schema
          .field(segments.head)
          .flatMap { top =>
            segments
              .tail
              .foldLeft(Option(Seq(top))) { (acc, seg) =>
                acc.flatMap { chain =>
                  chain.last match
                    case g: ParquetField.Group =>
                      g.field(seg).map(chain :+ _)
                    case _ =>
                      None
                }
              }
          }
      case None =>
        None

  /** The leaf column a filter names, or why a row filter can't use it */
  private[parquet] def leaf(
      schema: ParquetSchema,
      name: String
  ): Either[String, (Seq[ParquetField], ParquetField.Primitive)] =
    resolve(schema, name) match
      case None =>
        Left(s"No column named ${name}. Columns: ${schema.fields.map(_.name).mkString(", ")}")
      case Some(chain) if chain.exists(_.isRepeated) =>
        Left(s"Column ${name} is a list or inside one, which filters don't support")
      case Some(chain) =>
        chain.last match
          case p: ParquetField.Primitive =>
            Right((chain, p))
          case g: ParquetField.Group =>
            g.logicalType match
              case Some(LogicalType.List | LogicalType.Map) =>
                Left(s"Column ${name} is a list or map, which filters don't support")
              case _ =>
                Left(
                  s"Column ${name} is a group. Name one of its fields, such as ${name}.${g
                      .children
                      .headOption
                      .map(_.name)
                      .getOrElse("x")}"
                )

  // ---- Statistics ----

  /** False only when the statistics prove that no row in the row group matches */
  private[parquet] def mayMatch(
      f: ParquetFilter,
      schema: ParquetSchema,
      rg: RowGroupMeta,
      binaryAsString: Boolean = false
  ): Boolean = normalizedMayMatch(normalize(f), schema, rg, binaryAsString)

  private def normalizedMayMatch(
      f: ParquetFilter,
      schema: ParquetSchema,
      rg: RowGroupMeta,
      binaryAsString: Boolean
  ): Boolean =
    f match
      case And(a, b) =>
        normalizedMayMatch(a, schema, rg, binaryAsString) &&
        normalizedMayMatch(b, schema, rg, binaryAsString)
      case Or(a, b) =>
        normalizedMayMatch(a, schema, rg, binaryAsString) ||
        normalizedMayMatch(b, schema, rg, binaryAsString)
      case IsNull(c) =>
        stats(c, schema, rg).forall { case (_, s) =>
          !s.nullCount.contains(0L)
        }
      case IsNotNull(c) =>
        stats(c, schema, rg).forall { case (_, s) =>
          !s.nullCount.contains(rg.numRows)
        }
      case Compare(c, op, v) =>
        stats(c, schema, rg).forall { case (p, s) =>
          !s.nullCount.contains(rg.numRows) &&
          bounds(p, s, binaryAsString).forall(_.mayMatch(op, v))
        }
      case OneOf(c, values) =>
        stats(c, schema, rg).forall { case (p, s) =>
          !s.nullCount.contains(rg.numRows) && (
            values == null ||
              bounds(p, s, binaryAsString).forall(b => values.exists(b.mayMatch(Op.Eq, _)))
          )
        }
      case In(c, set) =>
        stats(c, schema, rg).forall { case (p, s) =>
          inMayMatch(p, s, set, rg.numRows)
        }
      case Not(leaf) =>
        leaf
          .columnNames
          .forall { c =>
            stats(c, schema, rg).forall { case (p, s) =>
              !s.nullCount.contains(rg.numRows) &&
              bounds(p, s, binaryAsString).forall(_.mayFail(leaf))
            }
          }

  private def stats(
      column: String,
      schema: ParquetSchema,
      rg: RowGroupMeta
  ): Option[(ParquetField.Primitive, Statistics)] =
    leaf(schema, column) match
      case Right((_, p)) if p.columnIndex < rg.columns.size =>
        rg.columns(p.columnIndex).statistics.map(p -> _)
      case _ =>
        None

  /** The decoded min and max of a column's non-null values, except NaN */
  private final class Bounds(ord: ColumnOrder, min: Any, max: Any):
    /** False only when no value between the bounds satisfies `op v` */
    def mayMatch(op: Op, v: Any): Boolean = ord
      .key(v)
      .forall { key =>
        op match
          case Op.Eq =>
            ord.cmpKey(min, key) <= 0 && ord.cmpKey(max, key) >= 0
          case Op.Lt =>
            ord.cmpKey(min, key) < 0
          case Op.LtEq =>
            ord.cmpKey(min, key) <= 0
          case Op.Gt =>
            ord.cmpKey(max, key) > 0
          case Op.GtEq =>
            ord.cmpKey(max, key) >= 0
      }

    /** Whether every value is known to equal v */
    private def isAll(v: Any): Boolean = ord
      .key(v)
      .exists(key => ord.cmpKey(min, key) == 0 && ord.cmpKey(max, key) == 0)

    /** False only when every value satisfies the leaf filter */
    def mayFail(leaf: ParquetFilter): Boolean =
      ord match
        case _: RealOrder =>
          // NaN fails every comparison, and the bounds leave it out
          true
        case _ =>
          leaf match
            case Compare(_, op, v) =>
              opposite(op).fold(!isAll(v))(mayMatch(_, v))
            case OneOf(_, values) =>
              values == null || !values.exists(isAll)
            case In(_, set) =>
              (ord, min, max) match
                case (o: IntOrder, lo: Long, hi: Long) if set != null && !o.isUnsigned64 =>
                  lo != hi || !set.contains(lo)
                case _ =>
                  true
            case _ =>
              true

  end Bounds

  /** The bounds the statistics hold, if filters can compare the column and trust them */
  private def bounds(
      p: ParquetField.Primitive,
      s: Statistics,
      binaryAsString: Boolean
  ): Option[Bounds] =
    for
      ord <- order(p, binaryAsString)
      if ord.trusts(s)
      minB <- s.min
      maxB <- s.max
      min  <- ord.decode(minB)
      max  <- ord.decode(maxB)
    yield Bounds(ord, min, max)

  private def inMayMatch(
      p: ParquetField.Primitive,
      s: Statistics,
      set: IntegerSet,
      numRows: Long
  ): Boolean =
    if set == null then
      // The row filter reports a null set; row-group pruning just reads the row group
      true
    else if s.nullCount.contains(numRows) then
      false
    else
      membershipOrder(p) match
        case Right(ord) if ord.trusts(s) =>
          (
            for
              minB <- s.min
              maxB <- s.max
              min  <- ord.decode(minB)
              max  <- ord.decode(maxB)
            yield set.mayIntersect(min.asInstanceOf[Long], max.asInstanceOf[Long])
          ).getOrElse(true)
        case _ =>
          true

  /**
    * The order of a column [[ParquetFilter.In]] can test: INT32 and INT64 integers (unsigned up to
    * 32 bits) and DATE, whose values are all Longs in signed order
    */
  private[parquet] def membershipOrder(p: ParquetField.Primitive): Either[String, IntOrder] =
    order(p, binaryAsString = false) match
      case Some(o: IntOrder) if o.physical != PhysicalType.BOOLEAN && !o.isUnsigned64 =>
        Right(o)
      case _ =>
        Left(
          s"isIn tests INT32, INT64, and DATE columns, and ${p.name} is ${describe(
              p
            )}. Give the literals of other columns as isIn(Seq[Any](...))"
        )

  // ---- Literals and column orders ----

  /** A filter literal converted to a column's domain */
  private[parquet] enum Key:
    /** Integers, DATE (epoch days), and BOOLEAN (0 or 1) */
    case Num(v: Long)

    /**
      * An Instant or LocalTime in the column's unit, or a number as a DECIMAL column's unscaled
      * value: `floor`, plus `rest` = 1 when the literal lies just above it, -1 just below it (only
      * when it is beyond the column's range), and 0 when it is exact
      */
    case Time(floor: Long, rest: Int)

    case Real(v: Double)
    case Bytes(v: Array[Byte])

    /** [[Time]] for a DECIMAL stored as bytes: `floor` is a big-endian two's complement integer */
    case Wide(floor: Array[Byte], rest: Int)

    /** A literal above (1) or below (-1) every value of a DECIMAL stored as bytes */
    case Beyond(signum: Int)

    /** An INT96 timestamp */
    case Moment(v: Instant)

  /**
    * How a column's values compare with each other and with filter literals. Statistics decode to
    * the same domain the literal keys use.
    */
  private[parquet] sealed abstract class ColumnOrder:
    /** The literal in this column's domain, or why it can't be converted without loss */
    def key(v: Any): Either[String, Key]

    /** A PLAIN-encoded statistics value in this column's domain */
    def decode(b: Array[Byte]): Option[Any]

    /** Compares two decoded statistics values */
    def cmp(a: Any, b: Any): Int

    /** Compares a decoded statistics value with a literal key */
    def cmpKey(a: Any, k: Key): Int

    /** Whether min and max were written in the order this column needs */
    def trusts(s: Statistics): Boolean = true

  /** INT32/INT64 integers (signed or unsigned), DATE, and BOOLEAN, compared as Long */
  private[parquet] final class IntOrder(
      val physical: PhysicalType,
      val unsignedBits: Int,
      val isDate: Boolean
  ) extends ColumnOrder:
    def isUnsigned64: Boolean = unsignedBits == 64

    /** An INT32 value as this column's Long */
    inline def ofInt(v: Int): Long =
      if unsignedBits == 32 then
        v.toLong & 0xffffffffL
      else
        v.toLong

    inline def compareLong(a: Long, b: Long): Int =
      if isUnsigned64 then
        java.lang.Long.compareUnsigned(a, b)
      else
        java.lang.Long.compare(a, b)

    def key(v: Any): Either[String, Key] =
      if physical == PhysicalType.BOOLEAN then
        v match
          case b: Boolean =>
            Right(
              Key.Num(
                if b then
                  1L
                else
                  0L
              )
            )
          case _ =>
            Left("a Boolean")
      else if isDate then
        v match
          case d: LocalDate =>
            Right(Key.Num(d.toEpochDay))
          case s: String =>
            try
              Right(Key.Num(LocalDate.parse(s).toEpochDay))
            catch
              case _: java.time.format.DateTimeParseException =>
                Left("a LocalDate or an ISO date string such as 2026-11-20")
          case _ =>
            Left("a LocalDate or an ISO date string such as 2026-11-20")
      else
        val expected =
          if unsignedBits > 0 then
            "a non-negative integer"
          else
            "an integer (Int, Long, Short, Byte, or a string of digits)"
        val asLong: Option[Long] =
          v match
            case i: Int =>
              Some(i.toLong)
            case l: Long =>
              Some(l)
            case s: Short =>
              Some(s.toLong)
            case b: Byte =>
              Some(b.toLong)
            case s: String =>
              s.toLongOption
            case b: BigInt if isUnsigned64 && b >= 0 && b.bitLength <= 64 =>
              Some(b.toLong)
            case b: BigInt if b.isValidLong =>
              Some(b.toLong)
            case _ =>
              None
        asLong match
          case Some(l) if isUnsigned64 && l < 0 && !v.isInstanceOf[BigInt] =>
            Left(expected)
          case Some(_) if isUnsigned64 && v.isInstanceOf[BigInt] && v.asInstanceOf[BigInt] < 0 =>
            Left(expected)
          case Some(l) =>
            Right(Key.Num(l))
          case None =>
            Left(expected)

    end key

    def decode(b: Array[Byte]): Option[Any] =
      physical match
        case PhysicalType.BOOLEAN if b.length == 1 =>
          Some((b(0) & 1).toLong)
        case PhysicalType.INT32 if b.length == 4 =>
          Some(ofInt(Bytes.intLE(b, 0)))
        case PhysicalType.INT64 if b.length == 8 =>
          Some(Bytes.longLE(b, 0))
        case _ =>
          None

    def cmp(a: Any, b: Any): Int = compareLong(a.asInstanceOf[Long], b.asInstanceOf[Long])

    def cmpKey(a: Any, k: Key): Int =
      k match
        case Key.Num(v) =>
          compareLong(a.asInstanceOf[Long], v)
        case _ =>
          throw IllegalStateException(s"Unexpected key ${k}")

    // Old writers ordered unsigned values as signed in the deprecated min/max fields
    override def trusts(s: Statistics): Boolean = unsignedBits == 0 || !s.isLegacyMinMax

  end IntOrder

  /** INT32 or INT64 values in signed order whose literals become a [[Key.Time]] */
  private[parquet] sealed abstract class ScaledOrder(val physical: PhysicalType)
      extends ColumnOrder:
    def decode(b: Array[Byte]): Option[Any] =
      physical match
        case PhysicalType.INT32 if b.length == 4 =>
          Some(Bytes.intLE(b, 0).toLong)
        case PhysicalType.INT64 if b.length == 8 =>
          Some(Bytes.longLE(b, 0))
        case _ =>
          None

    def cmp(a: Any, b: Any): Int = java
      .lang
      .Long
      .compare(a.asInstanceOf[Long], b.asInstanceOf[Long])

    def cmpKey(a: Any, k: Key): Int =
      k match
        case Key.Time(floor, rest) =>
          compareTime(a.asInstanceOf[Long], floor, rest)
        case _ =>
          throw IllegalStateException(s"Unexpected key ${k}")

  end ScaledOrder

  /**
    * TIME in any unit, compared exactly with a LocalTime. A literal finer than the unit lies
    * between two values.
    */
  private[parquet] final class TimeOfDayOrder(physical: PhysicalType, val unit: TimeUnit)
      extends ScaledOrder(physical):
    private val nanosPerUnit = LogicalValues.nanosPerUnit(unit)

    def key(v: Any): Either[String, Key] =
      val expected = "a LocalTime or an ISO time string such as 09:30:00"
      v match
        case t: LocalTime =>
          Right(timeKey(t))
        case s: String =>
          try
            Right(timeKey(PrimitiveWeaver.parseLocalTime(s)))
          catch
            case _: java.time.DateTimeException =>
              Left(expected)
        case _ =>
          Left(expected)

    private def timeKey(t: LocalTime): Key =
      val nanos = t.toNanoOfDay
      Key.Time(
        nanos / nanosPerUnit,
        if nanos % nanosPerUnit != 0 then
          1
        else
          0
      )

    // A bound outside one day is corrupt
    override def decode(b: Array[Byte]): Option[Any] = super
      .decode(b)
      .filter { v =>
        val x = v.asInstanceOf[Long]
        x >= 0 && x < LogicalValues.NanosPerDay / nanosPerUnit
      }

  end TimeOfDayOrder

  /** INT64 TIMESTAMP in any unit, compared exactly with an Instant */
  private[parquet] final class TimeOrder(val unit: TimeUnit)
      extends ScaledOrder(PhysicalType.INT64):
    def key(v: Any): Either[String, Key] =
      v match
        case t: Instant =>
          Right(timeKey(t))
        case _ =>
          Left("an Instant")

    private def timeKey(t: Instant): Key =
      val perSec =
        unit match
          case TimeUnit.MILLIS =>
            1000L
          case TimeUnit.MICROS =>
            1000000L
          case TimeUnit.NANOS =>
            1000000000L
      val nanosPerUnit = 1000000000L / perSec
      try
        val floor = Math.addExact(
          Math.multiplyExact(t.getEpochSecond, perSec),
          t.getNano / nanosPerUnit
        )
        Key.Time(
          floor,
          if t.getNano % nanosPerUnit != 0 then
            1
          else
            0
        )
      catch
        case _: ArithmeticException =>
          // Beyond the unit's range: above or below every value
          if t.getEpochSecond > 0 then
            Key.Time(Long.MaxValue, 1)
          else
            Key.Time(Long.MinValue, -1)

  end TimeOrder

  /**
    * DECIMAL stored as INT32 or INT64, compared exactly by unscaled value. A literal with more
    * fractional digits than the column's scale lies between two unscaled values, so its key is a
    * [[Key.Time]]-style floor and rest, as for an Instant finer than a timestamp's unit.
    */
  private[parquet] final class DecimalOrder(physical: PhysicalType, val scale: Int)
      extends ScaledOrder(physical):
    def key(v: Any): Either[String, Key] = decimalLiteral(v).map(decimalKey)

    private def decimalKey(x: BigDecimal): Key =
      // Every Long has at most 19 digits
      unscaled(x, scale, maxDigits = 19) match
        case Right((floor, rest)) if floor.bitLength() < 64 =>
          Key.Time(floor.longValue(), rest)
        case Right((floor, _)) =>
          beyond(floor.signum())
        case Left(signum) =>
          beyond(signum)

    // Beyond every INT64 value: above or below all of them
    private def beyond(signum: Int): Key =
      if signum > 0 then
        Key.Time(Long.MaxValue, 1)
      else
        Key.Time(Long.MinValue, -1)

  end DecimalOrder

  private def decimalLiteral(v: Any): Either[String, BigDecimal] =
    val d: Option[BigDecimal] =
      v match
        case d: BigDecimal =>
          Some(d)
        case d: java.math.BigDecimal =>
          Some(BigDecimal(d))
        case i: Int =>
          Some(BigDecimal(i))
        case l: Long =>
          Some(BigDecimal(l))
        case s: Short =>
          Some(BigDecimal(s.toInt))
        case b: Byte =>
          Some(BigDecimal(b.toInt))
        case b: BigInt =>
          Some(BigDecimal(b))
        case s: String =>
          try
            Some(BigNumberText.toBigDecimal(s))
          catch
            case _: NumberFormatException =>
              None
        case _ =>
          None
    d.toRight(
      s"a BigDecimal, an integer, or a decimal string of up to ${BigNumberText
          .MaxDigits} digits such as \"0.05\""
    )

  /**
    * `x` as an unscaled value of a column with this scale: its floor, and 1 when `x` lies above the
    * floor, else 0. Left is the sign of an `x` with more than `maxDigits` integer digits, whose
    * digits (a billion for 1e999999999) are never built.
    */
  private def unscaled(
      x: BigDecimal,
      scale: Int,
      maxDigits: Int
  ): Either[Int, (java.math.BigInteger, Int)] =
    val d         = x.bigDecimal
    val intDigits = d.precision().toLong - d.scale() + scale
    if d.signum() == 0 then
      Right((java.math.BigInteger.ZERO, 0))
    else if intDigits > maxDigits then
      Left(d.signum())
    else if intDigits <= 0 then
      // Strictly between -1 and 1, and not 0
      if d.signum() > 0 then
        Right((java.math.BigInteger.ZERO, 1))
      else
        Right((java.math.BigInteger.ONE.negate(), 1))
    else
      val v     = d.scaleByPowerOfTen(scale)
      val floor = v.setScale(0, java.math.RoundingMode.FLOOR)
      val rest  =
        if floor.compareTo(v) != 0 then
          1
        else
          0
      Right((floor.toBigInteger, rest))

  end unscaled

  /**
    * DECIMAL stored as BYTE_ARRAY or FIXED_LEN_BYTE_ARRAY: big-endian two's complement unscaled
    * values, compared as [[DecimalOrder]] does
    *
    * @param typeLength
    *   the bytes of a value, or 0 when values have any length
    */
  private[parquet] final class WideDecimalOrder(val scale: Int, val typeLength: Int)
      extends ColumnOrder:
    def key(v: Any): Either[String, Key] = decimalLiteral(v).map { x =>
      unscaled(x, scale, maxDigits = 4096) match
        case Right((floor, rest)) =>
          Key.Wide(floor.toByteArray, rest)
        case Left(signum) =>
          Key.Beyond(signum)
    }

    def decode(b: Array[Byte]): Option[Any] =
      Option.when(
        if typeLength > 0 then
          b.length == typeLength
        else
          b.length > 0
      )(b)

    def cmp(a: Any, b: Any): Int =
      val x = a.asInstanceOf[Array[Byte]]
      val y = b.asInstanceOf[Array[Byte]]
      ColumnStats.signedCompare(x, 0, x.length, y, 0, y.length)

    def cmpKey(a: Any, k: Key): Int =
      k match
        case Key.Wide(floor, rest) =>
          val x = a.asInstanceOf[Array[Byte]]
          compareWide(x, 0, x.length, floor, rest)
        case Key.Beyond(signum) =>
          -signum
        case _ =>
          throw IllegalStateException(s"Unexpected key ${k}")

    // The deprecated min/max have no defined order for byte arrays, and a bound cut short is
    // another number
    override def trusts(s: Statistics): Boolean =
      !s.isLegacyMinMax && !s.isMinExact.contains(false) && !s.isMaxExact.contains(false)

  end WideDecimalOrder

  private def compareWide(x: Array[Byte], off: Int, len: Int, floor: Array[Byte], rest: Int): Int =
    val c = ColumnStats.signedCompare(x, off, len, floor, 0, floor.length)
    if c != 0 then
      c
    else
      -rest

  inline def compareTime(v: Long, floor: Long, rest: Int): Int =
    if v != floor then
      java.lang.Long.compare(v, floor)
    else
      -rest

  /** INT96 timestamps (written by Spark, Hive, and Impala). Their statistics are not trusted. */
  private[parquet] object Int96Order extends ColumnOrder:
    def key(v: Any): Either[String, Key] =
      v match
        case t: Instant =>
          Right(Key.Moment(t))
        case _ =>
          Left("an Instant")

    def decode(b: Array[Byte]): Option[Any] = None
    def cmp(a: Any, b: Any): Int            = 0
    def cmpKey(a: Any, k: Key): Int         = 0
    override def trusts(s: Statistics)      = false

  private final val MaxExactDouble = 1L << 53

  /** FLOAT and DOUBLE, compared as Double */
  private[parquet] final class RealOrder(isFloat: Boolean) extends ColumnOrder:
    def key(v: Any): Either[String, Key] =
      val d: Option[Double] =
        v match
          case d: Double =>
            Some(d)
          case f: Float =>
            Some(f.toDouble)
          case i: Int =>
            Some(i.toDouble)
          case s: Short =>
            Some(s.toDouble)
          case b: Byte =>
            Some(b.toDouble)
          case l: Long if l >= -MaxExactDouble && l <= MaxExactDouble =>
            Some(l.toDouble)
          case _ =>
            None
      d match
        case Some(x) if x.isNaN =>
          Left("a number other than NaN, which never matches a comparison")
        case Some(x) =>
          Right(Key.Real(x + 0.0))
        case None =>
          Left("a Double, a Float, or an integer within ±2^53")

    def decode(b: Array[Byte]): Option[Any] =
      val d =
        if isFloat && b.length == 4 then
          Some(java.lang.Float.intBitsToFloat(Bytes.intLE(b, 0)).toDouble)
        else if !isFloat && b.length == 8 then
          Some(java.lang.Double.longBitsToDouble(Bytes.longLE(b, 0)))
        else
          None
      // NaN statistics say nothing about the order; + 0.0 turns -0.0 into 0.0, since the two
      // compare equal in data
      d.filterNot(_.isNaN).map(_ + 0.0)

    def cmp(a: Any, b: Any): Int = java
      .lang
      .Double
      .compare(a.asInstanceOf[Double], b.asInstanceOf[Double])

    def cmpKey(a: Any, k: Key): Int =
      k match
        case Key.Real(v) =>
          java.lang.Double.compare(a.asInstanceOf[Double], v)
        case _ =>
          throw IllegalStateException(s"Unexpected key ${k}")

  end RealOrder

  /** STRING, ENUM, and untyped binary read as strings, compared as unsigned UTF-8 bytes */
  private[parquet] object BytesOrder extends ColumnOrder:
    def key(v: Any): Either[String, Key] =
      v match
        case s: String =>
          Right(Key.Bytes(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
        case _ =>
          Left("a String")

    def decode(b: Array[Byte]): Option[Any] = Some(b)

    def cmp(a: Any, b: Any): Int =
      val x = a.asInstanceOf[Array[Byte]]
      val y = b.asInstanceOf[Array[Byte]]
      compareBytes(x, 0, x.length, y)

    def cmpKey(a: Any, k: Key): Int =
      k match
        case Key.Bytes(v) =>
          val x = a.asInstanceOf[Array[Byte]]
          compareBytes(x, 0, x.length, v)
        case _ =>
          throw IllegalStateException(s"Unexpected key ${k}")

    // Old writers ordered the deprecated min/max as signed bytes
    override def trusts(s: Statistics): Boolean = !s.isLegacyMinMax

  /** Unsigned lexicographic order, which matches UTF-8 code point order */
  private[parquet] def compareBytes(x: Array[Byte], off: Int, len: Int, y: Array[Byte]): Int =
    val n = math.min(len, y.length)
    var i = 0
    var r = 0
    while r == 0 && i < n do
      r = Integer.compare(x(off + i) & 0xff, y(i) & 0xff)
      i += 1
    if r != 0 then
      r
    else
      Integer.compare(len, y.length)

  /** Strings in UTF-8 byte order (code point order), as string columns compare */
  private[parquet] def compareStrings(a: String, b: String): Int =
    val x = a.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    compareBytes(x, 0, x.length, b.getBytes(java.nio.charset.StandardCharsets.UTF_8))

  /**
    * How a column compares, or None for types filters don't understand, such as UUID
    */
  private[parquet] def order(
      p: ParquetField.Primitive,
      binaryAsString: Boolean
  ): Option[ColumnOrder] =
    (p.physicalType, p.logicalType) match
      case (PhysicalType.BOOLEAN, None) =>
        Some(IntOrder(PhysicalType.BOOLEAN, 0, isDate = false))
      case (PhysicalType.INT32, None | Some(LogicalType.Integer(_, true))) =>
        Some(IntOrder(PhysicalType.INT32, 0, isDate = false))
      case (PhysicalType.INT32, Some(LogicalType.Integer(bits, false))) =>
        Some(IntOrder(PhysicalType.INT32, bits, isDate = false))
      case (PhysicalType.INT32, Some(LogicalType.Date)) =>
        Some(IntOrder(PhysicalType.INT32, 0, isDate = true))
      case (PhysicalType.INT64, None | Some(LogicalType.Integer(_, true))) =>
        Some(IntOrder(PhysicalType.INT64, 0, isDate = false))
      case (PhysicalType.INT64, Some(LogicalType.Integer(64, false))) =>
        Some(IntOrder(PhysicalType.INT64, 64, isDate = false))
      case (PhysicalType.INT64, Some(LogicalType.Timestamp(_, unit))) =>
        Some(TimeOrder(unit))
      case (PhysicalType.INT32, Some(LogicalType.Time(_, unit @ TimeUnit.MILLIS))) =>
        Some(TimeOfDayOrder(PhysicalType.INT32, unit))
      case (
            PhysicalType.INT64,
            Some(LogicalType.Time(_, unit @ (TimeUnit.MICROS | TimeUnit.NANOS)))
          ) =>
        Some(TimeOfDayOrder(PhysicalType.INT64, unit))
      case (PhysicalType.INT32 | PhysicalType.INT64, Some(LogicalType.Decimal(scale, _))) =>
        Some(DecimalOrder(p.physicalType, scale))
      case (
            PhysicalType.BYTE_ARRAY | PhysicalType.FIXED_LEN_BYTE_ARRAY,
            Some(LogicalType.Decimal(scale, _))
          ) =>
        Some(
          WideDecimalOrder(
            scale,
            if p.physicalType == PhysicalType.FIXED_LEN_BYTE_ARRAY then
              p.typeLength
            else
              0
          )
        )
      case (PhysicalType.INT96, None) =>
        Some(Int96Order)
      case (PhysicalType.FLOAT, None) =>
        Some(RealOrder(isFloat = true))
      case (PhysicalType.DOUBLE, None) =>
        Some(RealOrder(isFloat = false))
      case (PhysicalType.BYTE_ARRAY, Some(LogicalType.String | LogicalType.Enum)) =>
        Some(BytesOrder)
      case (PhysicalType.BYTE_ARRAY, None) if binaryAsString =>
        Some(BytesOrder)
      case _ =>
        None

  private def describe(p: ParquetField.Primitive): String =
    (p.physicalType.toString +: p.logicalType.map(_.toString).toSeq).mkString(" ")

  // ---- Row evaluation ----

  /**
    * A filter checked against the rows of batches with the given schema. Building it checks every
    * column and literal, so a filter it can't evaluate exactly fails before any row is read.
    */
  private[parquet] final class RowFilter(
      filter: ParquetFilter,
      schema: ParquetSchema,
      binaryAsString: Boolean
  ):
    import RowFilter.*

    private val tree: Node = compile(normalize(filter))

    /** The top-level columns the filter reads */
    val topColumns: Seq[String] =
      filter.columnNames.flatMap(n => resolve(schema, n).map(_.head.name)).distinct

    private def compile(f: ParquetFilter): Node =
      f match
        case And(a, b) =>
          allOf(compile(a), compile(b))
        case Or(a, b) =>
          Node.AnyOf(compile(a), compile(b))
        case IsNull(c) =>
          Node.Leaf(path(c), Test.Null)
        case IsNotNull(c) =>
          Node.Leaf(path(c), Test.NotNull)
        case Compare(c, op, v) =>
          val (path, ord, key) = comparison(c, v)
          Node.Leaf(path, compareTest(op, ord, key))
        case Not(Compare(c, op, v)) =>
          val (path, ord, key) = comparison(c, v)
          (opposite(op), key) match
            case (Some(o), Key.Num(_) | Key.Time(_, _)) =>
              Node.Leaf(path, compareTest(o, ord, key))
            case _ =>
              Node.Leaf(path, Test.Not(compareTest(op, ord, key)))
        case In(c, set) =>
          val (path, test) = member(c, set)
          Node.Leaf(path, test)
        case Not(In(c, set)) =>
          val (path, test) = member(c, set)
          Node.Leaf(path, Test.Not(test))
        case OneOf(c, values) =>
          val (path, tests) = oneOf(c, values)
          balanced(tests.map(Node.Leaf(path, _)), Node.AnyOf(_, _))
        case Not(OneOf(c, values)) =>
          val (path, tests) = oneOf(c, values)
          balanced(tests.map(t => Node.Leaf(path, Test.Not(t))), Node.AllOf(_, _))
        case Not(other) =>
          throw IllegalStateException(s"Not a normalized filter: ${other}")

    private def comparison(c: String, v: Any): (Seq[String], ColumnOrder, Key) =
      val (chain, p) = leafOf(c)
      if v == null then
        fail(s"Column ${c} is compared with null, which never matches. Use col(\"${c}\").isNull")
      val ord = orderOf(c, p)
      (chain.map(_.name), ord, keyOf(c, p, ord, v))

    private def orderOf(c: String, p: ParquetField.Primitive): ColumnOrder = order(
      p,
      binaryAsString
    ).getOrElse(
      fail(
        s"Column ${c} is ${describe(p)}, which filters can't compare${
            if p.physicalType == PhysicalType.BYTE_ARRAY && p.logicalType.isEmpty then
              ". Read it as strings with withBinaryAsString(true)"
            else
              ""
          }. Use withRowGroupFilter, which skips only the row groups it can check"
      )
    )

    private def keyOf(c: String, p: ParquetField.Primitive, ord: ColumnOrder, v: Any): Key = ord
      .key(v)
      .fold(
        expected =>
          fail(
            s"Column ${c} (${describe(p)}) can't be compared with ${v} (${v
                .getClass
                .getSimpleName}). Use ${expected}"
          ),
        identity
      )

    private def member(c: String, set: IntegerSet): (Seq[String], Test) =
      val (chain, p) = leafOf(c)
      if set == null then
        fail(s"Column ${c} is tested against a null set")
      (chain.map(_.name), Test.Member(membershipOrder(p).fold(fail, identity), set))

    /** The tests a value passes one of when it equals a literal: one set test for integers */
    private def oneOf(c: String, values: Seq[Any]): (Seq[String], Seq[Test]) =
      val (chain, p) = leafOf(c)
      if values == null || values.contains(null) then
        fail(s"Column ${c} is tested against null, which never matches. Use col(\"${c}\").isNull")
      val ord   = orderOf(c, p)
      val keys  = values.distinct.map(keyOf(c, p, ord, _))
      val tests =
        membershipOrder(p) match
          case Right(o) =>
            val longs = keys.collect { case Key.Num(k) =>
              k
            }
            Test.Member(o, IntegerSet.of(longs)) +:
              keys
                .filter {
                  case Key.Num(_) =>
                    false
                  case _ =>
                    true
                }
                .map(compareTest(Op.Eq, ord, _))
          case _ if keys.isEmpty =>
            Seq(Test.Never)
          case _ =>
            keys.map(compareTest(Op.Eq, ord, _))
      (chain.map(_.name), tests)

    private def leafOf(c: String): (Seq[ParquetField], ParquetField.Primitive) = leaf(schema, c)
      .fold(fail, identity)

    /** The path of a column checked for nulls, which may also be a struct, list, or map */
    private def path(c: String): Seq[String] =
      resolve(schema, c) match
        case None =>
          fail(leaf(schema, c).left.getOrElse(s"No column named ${c}"))
        case Some(chain) if chain.exists(_.isRepeated) =>
          fail(s"Column ${c} is inside a list or map, which filters don't support")
        case Some(chain) =>
          chain.map(_.name)

    /** Which rows of the batch match */
    def matches(batch: ColumnBatch): Array[Boolean] =
      val out = new Array[Boolean](batch.numRows)
      val ks  = keptRows(batch)
      var i   = 0
      while i < ks.length do
        out(ks(i)) = true
        i += 1
      out

    /** The numbers of the matching rows, in order */
    def keptRows(batch: ColumnBatch): Array[Int] =
      val n = batch.numRows
      select(columnOf(batch, _), _ => null, Array.range(0, n), n)

    /**
      * The rows among the first `n` of `rows` (in ascending order) that match, in order.
      * `column(name)` gives a top-level column, and `position(name)` the index in that column of
      * each row number, or null when the column holds row `r` at index `r`.
      *
      * Each conjunct tests only the rows the conjuncts before it kept, and a disjunct only the rows
      * the disjuncts before it rejected. Negations are moved down to the leaves, where they keep
      * only non-null values, so a test of a null value fails the row right away: the rows this
      * keeps are those three-valued logic finds true.
      */
    def select(
        column: String => ColumnVector,
        position: String => Array[Int],
        rows: Array[Int],
        n: Int
    ): Array[Int] =
      val s = selectRows(tree, column, position, rows, n)
      if s.rows.length == s.n then
        s.rows
      else
        java.util.Arrays.copyOf(s.rows, s.n)

    /** The batch with only the matching rows */
    def apply(batch: ColumnBatch): ColumnBatch =
      if batch.numRows == 0 then
        batch
      else
        val rows = keptRows(batch)
        if rows.length == batch.numRows then
          batch
        else
          ColumnBatch(rows.length, batch.columns.map(ColumnVector.take(_, rows)))

  end RowFilter

  private[parquet] object RowFilter:
    enum Test:
      case Null
      case NotNull

      /**
        * The values in the inclusive range [lo, hi] (empty when lo > hi) of the order's Long
        * domain: integers, DATE days, BOOLEAN as 0 or 1, TIME and TIMESTAMP units, and unscaled
        * DECIMALs. Unsigned 64-bit values are compared with the sign bit flipped.
        */
      case Range(order: ColumnOrder, lo: Long, hi: Long)

      case Cmp(op: Op, order: ColumnOrder, key: Key)
      case Member(order: IntOrder, set: IntegerSet)

      /** No value */
      case Never

      /** The non-null values the test rejects */
      case Not(test: Test)

    enum Node:
      case Leaf(path: Seq[String], test: Test)
      case AllOf(a: Node, b: Node)
      case AnyOf(a: Node, b: Node)

    private def fail(msg: String): Nothing = throw IllegalArgumentException(msg)

    /**
      * The test of `compare(value, key) op 0`. Integer, date, boolean, timestamp, and decimal keys
      * become a [[Test.Range]], computed once here rather than for each batch.
      */
    private[parquet] def compareTest(op: Op, ord: ColumnOrder, key: Key): Test =
      (ord, key) match
        case (o: IntOrder, Key.Num(k)) if o.isUnsigned64 =>
          val (lo, hi) = longRange(op, k ^ Long.MinValue, 0)
          Test.Range(ord, lo, hi)
        case (_, Key.Num(k)) =>
          val (lo, hi) = longRange(op, k, 0)
          Test.Range(ord, lo, hi)
        case (_, Key.Time(floor, rest)) =>
          val (lo, hi) = longRange(op, floor, rest)
          Test.Range(ord, lo, hi)
        case _ =>
          Test.Cmp(op, ord, key)

    /**
      * `a AND b`, with the ranges on one column merged into one test: `x >= 1 AND x <= 20` tests
      * each row once. A merged range takes the place of the first of its conjuncts, so the order of
      * the tests stays as given.
      */
    private[parquet] def allOf(a: Node, b: Node): Node =
      def conjuncts(n: Node, rest: List[Node]): List[Node] =
        n match
          case Node.AllOf(x, y) =>
            conjuncts(x, conjuncts(y, rest))
          case other =>
            other :: rest
      val merged =
        conjuncts(b, Nil).foldLeft(conjuncts(a, Nil).toVector) { (acc, c) =>
          c match
            case Node.Leaf(path, r: Test.Range) =>
              acc.indexWhere {
                case Node.Leaf(p, _: Test.Range) =>
                  p == path
                case _ =>
                  false
              } match
                case -1 =>
                  acc :+ c
                case i =>
                  val Node.Leaf(_, q: Test.Range) = acc(i): @unchecked
                  acc.updated(
                    i,
                    Node.Leaf(path, Test.Range(q.order, math.max(q.lo, r.lo), math.min(q.hi, r.hi)))
                  )
            case other =>
              acc :+ other
        }
      balanced(merged, Node.AllOf(_, _))

    /** Joins the nodes in a tree of logarithmic depth, so a long list can't overflow the stack */
    private def balanced(nodes: Seq[Node], join: (Node, Node) => Node): Node =
      if nodes.size == 1 then
        nodes.head
      else
        val (a, b) = nodes.splitAt(nodes.size / 2)
        join(balanced(a, join), balanced(b, join))

    /** The first `n` entries of `rows` */
    private final class Selection(val rows: Array[Int], val n: Int)

    private val NoRows = Selection(Array.emptyIntArray, 0)

    private def columnOf(batch: ColumnBatch, name: String): ColumnVector = batch
      .columns
      .find(_.name == name)
      .getOrElse(throw IllegalStateException(s"Column ${name} was not read"))

    private def selectRows(
        node: Node,
        column: String => ColumnVector,
        position: String => Array[Int],
        rows: Array[Int],
        n: Int
    ): Selection =
      node match
        case Node.AllOf(a, b) =>
          val x = selectRows(a, column, position, rows, n)
          if x.n == 0 then
            x
          else
            selectRows(b, column, position, x.rows, x.n)
        case Node.AnyOf(a, b) =>
          val x = selectRows(a, column, position, rows, n)
          if x.n == n then
            x
          else
            val rest = without(rows, n, x)
            val y    = selectRows(b, column, position, rest.rows, rest.n)
            union(x, y)
        case Node.Leaf(path, test) =>
          leafRows(path, test, column(path.head), position(path.head), rows, n)

    /** The rows of the first `n` of `rows` that `x`, a subset of them, doesn't hold */
    private def without(rows: Array[Int], n: Int, x: Selection): Selection =
      val out = new Array[Int](n - x.n)
      var m   = 0
      var k   = 0
      var j   = 0
      while j < n do
        val r = rows(j)
        if k < x.n && x.rows(k) == r then
          k += 1
        else
          out(m) = r
          m += 1
        j += 1
      Selection(out, m)

    /** The rows of two disjoint ascending selections, in ascending order */
    private def union(x: Selection, y: Selection): Selection =
      if y.n == 0 then
        x
      else
        val out = new Array[Int](x.n + y.n)
        var i   = 0
        var j   = 0
        var m   = 0
        while i < x.n || j < y.n do
          if j >= y.n || (i < x.n && x.rows(i) < y.rows(j)) then
            out(m) = x.rows(i)
            i += 1
          else
            out(m) = y.rows(j)
            j += 1
          m += 1
        Selection(out, m)

    /**
      * The rows among the first `n` of `rows` whose value, at index `i` of the vector, is not null
      * and passes `ok(i)`. `position` maps a row to its index (null: the row is its index), and
      * `nulls` marks the null indexes (null: none). One loop per case, so the JIT sees no per-row
      * branch on either, and no array of indexes is built.
      */
    private inline def keep(rows: Array[Int], n: Int, position: Array[Int], nulls: Array[Boolean])(
        inline ok: Int => Boolean
    ): Selection =
      val out = new Array[Int](n)
      var m   = 0
      var j   = 0
      if position == null then
        if nulls == null then
          while j < n do
            val r = rows(j)
            out(m) = r
            if ok(r) then
              m += 1
            j += 1
        else
          while j < n do
            val r = rows(j)
            out(m) = r
            if !nulls(r) && ok(r) then
              m += 1
            j += 1
      else if nulls == null then
        while j < n do
          val r = rows(j)
          val i = position(r)
          out(m) = r
          if ok(i) then
            m += 1
          j += 1
      else
        while j < n do
          val r = rows(j)
          val i = position(r)
          out(m) = r
          if !nulls(i) && ok(i) then
            m += 1
          j += 1
      end if
      Selection(out, m)

    end keep

    private def leafRows(
        path: Seq[String],
        test: Test,
        top: ColumnVector,
        position: Array[Int],
        rows: Array[Int],
        n: Int
    ): Selection =
      // The vector at the path, and the nulls of every vector on the way
      var v     = top
      var nulls = v.nulls
      path
        .tail
        .foreach { seg =>
          v =
            v match
              case s: StructColumn =>
                s.child(seg).getOrElse(throw IllegalStateException(s"No field ${seg} in ${s.name}"))
              case other =>
                throw IllegalStateException(s"Column ${other.name} is not a struct")
          nulls = orNulls(nulls, v.nulls)
        }
      test match
        case Test.Null =>
          if nulls == null then
            NoRows
          else
            val ns = nulls
            keep(rows, n, position, null)(i => ns(i))
        case Test.NotNull =>
          if nulls == null then
            Selection(rows, n)
          else
            keep(rows, n, position, nulls)(_ => true)
        case Test.Range(ord, lo, hi) =>
          rangeRows(v, ord, lo, hi, position, nulls, rows, n, path)
        case Test.Cmp(op, ord, key) =>
          compareRows(v, op, ord, key, position, nulls, rows, n, path)
        case Test.Member(ord, set) =>
          memberRows(v, ord, set, position, nulls, rows, n, path)
        case Test.Never =>
          NoRows
        case Test.Not(t) =>
          val x = leafRows(path, Test.NotNull, top, position, rows, n)
          without(x.rows, x.n, leafRows(path, t, top, position, x.rows, x.n))

    end leafRows

    /** Null where either is: a struct's nulls with those of its field */
    private def orNulls(a: Array[Boolean], b: Array[Boolean]): Array[Boolean] =
      if a == null then
        b
      else if b == null then
        a
      else
        val out = new Array[Boolean](math.min(a.length, b.length))
        var i   = 0
        while i < out.length do
          out(i) = a(i) || b(i)
          i += 1
        out

    /**
      * The inclusive range `(lo, hi)` of the Long values `v` with `compare(v, literal) op 0`, where
      * the literal is `k` (`rest` = 0), just above it (1), or just below it (-1). Empty when lo >
      * hi.
      */
    private[parquet] def longRange(op: Op, k: Long, rest: Int): (Long, Long) =
      val empty = (1L, 0L)
      // The smallest value above the literal and the largest below it, if any
      val above =
        if rest < 0 then
          Some(k)
        else if k == Long.MaxValue then
          None
        else
          Some(k + 1)
      val below =
        if rest > 0 then
          Some(k)
        else if k == Long.MinValue then
          None
        else
          Some(k - 1)
      val exact = rest == 0
      op match
        case Op.Eq =>
          if exact then
            (k, k)
          else
            empty
        case Op.Lt =>
          below.fold(empty)(Long.MinValue -> _)
        case Op.LtEq =>
          if exact then
            (Long.MinValue, k)
          else
            below.fold(empty)(Long.MinValue -> _)
        case Op.Gt =>
          above.fold(empty)(_ -> Long.MaxValue)
        case Op.GtEq =>
          if exact then
            (k, Long.MaxValue)
          else
            above.fold(empty)(_ -> Long.MaxValue)

    end longRange

    /** Bits of the comparison results an operator accepts: 1 below, 2 equal, 4 above */
    private def acceptMask(op: Op): Int =
      op match
        case Op.Eq =>
          2
        case Op.Lt =>
          1
        case Op.LtEq =>
          3
        case Op.Gt =>
          4
        case Op.GtEq =>
          6

    private inline def accepts(mask: Int, c: Int): Boolean =
      ((mask >> (Integer.signum(c) + 1)) & 1) != 0

    /** The rows whose value lies in [lo, hi] of the order's Long domain (see [[Test.Range]]) */
    private def rangeRows(
        v: ColumnVector,
        ord: ColumnOrder,
        lo: Long,
        hi: Long,
        position: Array[Int],
        nulls: Array[Boolean],
        rows: Array[Int],
        n: Int,
        path: Seq[String]
    ): Selection =
      (v, ord) match
        case _ if lo > hi =>
          NoRows
        case (c: IntColumn, o: IntOrder) =>
          val a = c.values
          if o.unsignedBits == 32 then
            keep(rows, n, position, nulls) { i =>
              val x = a(i).toLong & 0xffffffffL
              x >= lo && x <= hi
            }
          else
            keep(rows, n, position, nulls) { i =>
              val x = a(i).toLong
              x >= lo && x <= hi
            }
        case (c: LongColumn, o: IntOrder) =>
          val a = c.values
          if o.isUnsigned64 then
            keep(rows, n, position, nulls) { i =>
              val x = a(i) ^ Long.MinValue
              x >= lo && x <= hi
            }
          else
            keep(rows, n, position, nulls) { i =>
              val x = a(i)
              x >= lo && x <= hi
            }
        case (c: BooleanColumn, _) =>
          val a = c.values
          // Which of false (0) and true (1) the range holds
          val f = lo <= 0 && hi >= 0
          val t = lo <= 1 && hi >= 1
          keep(rows, n, position, nulls) { i =>
            if a(i) then
              t
            else
              f
          }
        case (c: LongColumn, _: ScaledOrder) =>
          val a = c.values
          keep(rows, n, position, nulls) { i =>
            val x = a(i)
            x >= lo && x <= hi
          }
        case (c: IntColumn, _: ScaledOrder) =>
          val a = c.values
          keep(rows, n, position, nulls) { i =>
            val x = a(i).toLong
            x >= lo && x <= hi
          }
        case _ =>
          throw IllegalStateException(
            s"Can't compare ${v.getClass.getSimpleName} at ${path.mkString(
                "."
              )} with [${lo}, ${hi}]"
          )

    end rangeRows

    /**
      * The rows whose value compares with a floating-point, binary, or INT96 key as the operator
      * asks. Values are compared in the order's domain, as [[ColumnOrder.cmpKey]] compares
      * statistics; NaN satisfies no operator.
      */
    private def compareRows(
        v: ColumnVector,
        op: Op,
        ord: ColumnOrder,
        key: Key,
        position: Array[Int],
        nulls: Array[Boolean],
        rows: Array[Int],
        n: Int,
        path: Seq[String]
    ): Selection =
      val mask = acceptMask(op)
      (v, key) match
        case (c: DoubleColumn, Key.Real(k)) =>
          val a = c.values
          keep(rows, n, position, nulls)(i => realAccepts(mask, a(i), k))
        case (c: FloatColumn, Key.Real(k)) =>
          val a = c.values
          keep(rows, n, position, nulls)(i => realAccepts(mask, a(i).toDouble, k))
        case (c: BinaryColumn, Key.Bytes(k)) =>
          binaryRows(c, mask, position, nulls, rows, n)(compareBytes(_, _, _, k))
        case (c: BinaryColumn, Key.Wide(floor, rest)) =>
          binaryRows(c, mask, position, nulls, rows, n)(compareWide(_, _, _, floor, rest))
        case (c: BinaryColumn, Key.Beyond(signum)) =>
          keep(rows, n, position, nulls)(_ => accepts(mask, -signum))
        case (c: BinaryColumn, Key.Moment(k)) =>
          keep(rows, n, position, nulls) { i =>
            c.length(i) == 12 &&
            accepts(mask, LogicalValues.int96ToInstant(c.data, c.offsets(i)).compareTo(k))
          }
        case _ =>
          throw IllegalStateException(
            s"Can't compare ${v.getClass.getSimpleName} at ${path.mkString(".")} with ${key}"
          )
      end match

    end compareRows

    /** The rows whose bytes, given as an array, offset, and length, compare as `mask` accepts */
    private inline def binaryRows(
        c: BinaryColumn,
        mask: Int,
        position: Array[Int],
        nulls: Array[Boolean],
        rows: Array[Int],
        n: Int
    )(inline compare: (Array[Byte], Int, Int) => Int): Selection =
      // Dictionary-encoded values test each distinct entry once
      val dict    = c.dictionary
      val dictIdx = c.dictIndices
      if dict != null && dictIdx != null then
        val byEntry = new Array[Boolean](dict.size)
        var d       = 0
        while d < byEntry.length do
          byEntry(d) = accepts(
            mask,
            compare(dict.data, dict.offsets(d), dict.offsets(d + 1) - dict.offsets(d))
          )
          d += 1
        keep(rows, n, position, nulls) { i =>
          val e = dictIdx(i)
          if e >= 0 then
            byEntry(e)
          else
            accepts(mask, compare(c.data, c.offsets(i), c.length(i)))
        }
      else
        keep(rows, n, position, nulls) { i =>
          accepts(mask, compare(c.data, c.offsets(i), c.length(i)))
        }

    end binaryRows

    private inline def realAccepts(mask: Int, x: Double, k: Double): Boolean =
      (x < k && (mask & 1) != 0) ||
        (x == k && (mask & 2) != 0) ||
        (x > k && (mask & 4) != 0)

    /**
      * [[keep]] for the rows whose value is in `set`. The last value's answer is reused while the
      * value repeats: fact tables often store rows in runs that share a key (one order's date or
      * store), and a set lookup costs more than a comparison.
      */
    private inline def keepMembers(
        rows: Array[Int],
        n: Int,
        position: Array[Int],
        nulls: Array[Boolean],
        set: IntegerSet
    )(inline value: Int => Long): Selection =
      var last   = 0L
      var lastIn = set.contains(0L)
      keep(rows, n, position, nulls) { i =>
        val x = value(i)
        if x != last then
          last = x
          lastIn = set.contains(x)
        lastIn
      }

    /** The rows whose value is in the set */
    private def memberRows(
        v: ColumnVector,
        ord: IntOrder,
        set: IntegerSet,
        position: Array[Int],
        nulls: Array[Boolean],
        rows: Array[Int],
        n: Int,
        path: Seq[String]
    ): Selection =
      v match
        case c: IntColumn =>
          val a = c.values
          if ord.unsignedBits == 32 then
            keepMembers(rows, n, position, nulls, set)(i => a(i).toLong & 0xffffffffL)
          else
            keepMembers(rows, n, position, nulls, set)(i => a(i).toLong)
        case c: LongColumn =>
          val a = c.values
          keepMembers(rows, n, position, nulls, set)(i => a(i))
        case _ =>
          throw IllegalStateException(
            s"Can't test ${v.getClass.getSimpleName} at ${path.mkString(".")} for set membership"
          )

    end memberRows

  end RowFilter

end ParquetFilter
