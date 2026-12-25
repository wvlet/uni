package wvlet.uni.cloud.parquet.writer

import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.RecordBytes
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.io.codec.ByteBuf
import wvlet.uni.cloud.parquet.io.DoubleBuf
import wvlet.uni.cloud.parquet.io.IntBuf
import wvlet.uni.cloud.parquet.io.LongBuf
import wvlet.uni.msgpack.impl.PureScalaBufferPacker

import java.nio.charset.StandardCharsets
import java.time.Instant

/**
  * Splits a row into leaf column values with repetition and definition levels (Dremel striping),
  * the inverse of the reader's assembly. A row is a map of column names to values, or an array of
  * values in schema order, given as MessagePack bytes ([[shred]]), which are read as a stream with
  * no value tree in between, or as Scala values ([[shredRecord]]).
  *
  * Keys are matched by the exact name first, then by a match that ignores case, `_`, and `-`, so
  * `user_name` fills a `userName` column as it does when reading. When a key appears twice, the
  * first one counts. Each struct remembers the keys of its last map by position, starting with the
  * schema's order, so maps that repeat the same keys in the same order need no name lookup.
  *
  * A row is shredded into a staging area first and copied to the column writers only when every
  * value fits, so a rejected row leaves no partial values behind. Staged values stay unboxed.
  */
private[parquet] final class Shredder(schema: ParquetSchema):
  import Shredder.*

  private val leaves = schema.columns
  private val stages = leaves.map(Stage.of).toArray
  private val root   = StructNode(null, schema.fields.map(build).toArray)
  private val in     = MsgReader()
  // Holds the values of a record that have no direct path
  private lazy val packer = PureScalaBufferPacker()
  // Seconds and nanoseconds of the last timestamp read
  private val ts = new Array[Long](2)

  private def build(f: ParquetField): Node =
    f match
      case p: ParquetField.Primitive =>
        LeafNode(p, ValueConverter.forField(p))
      case g: ParquetField.Group =>
        g.logicalType match
          case Some(LogicalType.List) if isWrapper(g) =>
            g.children.head match
              case c: ParquetField.Group if isThreeLevelList(g, c) =>
                ListNode(g, build(c), Some(build(c.children.head)))
              case c =>
                ListNode(g, build(c), None)
          case Some(LogicalType.Map | LogicalType.MapKeyValue) if isWrapper(g) =>
            g.children.head match
              case kv: ParquetField.Group if kv.children.nonEmpty =>
                MapNode(g, LeafRange(kv), kv.children.map(build).toArray)
              case _ =>
                InvalidNode(g, "the map has no key_value group")
          case _ =>
            StructNode(g, g.children.map(build).toArray)

  /** Shreds a row into the staging area; throws ParquetException when a value does not fit */
  def shred(row: Array[Byte], len: Int): Unit =
    resetStages()
    in.reset(row, len)
    if in.isMap then
      writeStruct(root, 0, 0)
    else if in.isArray then
      val n = in.readArrayHeader()
      if n != root.children.length then
        throw ParquetException(
          s"A row of ${n} values does not match the ${root.children.length} columns of the schema"
        )
      root.children.foreach(writeField(_, 0, 0))
    else
      throw ParquetException(s"A row must be a map or an array, but got ${in.valueType}")

  private def resetStages(): Unit =
    var i = 0
    while i < stages.length do
      stages(i).reset()
      i += 1

  /**
    * Shreds a record given as Scala values, with the result of shredding what [[RecordBytes.pack]]
    * makes of it. The values of a map or a sequence are staged without packing them where a column
    * has a direct path for them.
    */
  def shredRecord(record: Any): Unit =
    packer.clear
    val staged =
      record match
        case m: Map[?, ?] =>
          resetStages()
          in.reset(packer.writtenArray, 0)
          stageMap(m)
        case s: Seq[?] if s.size == root.children.length =>
          resetStages()
          in.reset(packer.writtenArray, 0)
          var i = 0
          s.foreach { v =>
            stageField(root.children(i), v)
            i += 1
          }
          true
        case _ =>
          false
    if !staged then
      packer.clear
      RecordBytes.pack(packer, record)
      shred(packer.writtenArray, packer.writtenSize)

  /** Returns false for a map that needs the general path; its staged values are then dropped */
  private def stageMap(m: Map[?, ?]): Boolean =
    if root.sharesLooseNames then
      false
    else
      val order = root.keyOrder
      val seen  = root.seen
      java.util.Arrays.fill(seen, false)
      // Values under loose keys, which count only when no exact key fills their column
      var loose: Array[Any] = null
      var allStrings        = true
      val entries           = m.iterator
      var i                 = 0
      while allStrings && entries.hasNext do
        val e = entries.next()
        e._1 match
          case key: String =>
            val found = order.find(i, key)
            if found >= 0 then
              val c = found >> 1
              if (found & 1) == 0 then
                stageField(root.children(c), e._2)
                seen(c) = true
              else
                if loose == null then
                  loose = Array.fill[Any](root.children.length)(Unset)
                if loose(c).asInstanceOf[AnyRef] eq Unset then
                  loose(c) = e._2
            i += 1
          case _ =>
            allStrings = false
      if allStrings then
        var c = 0
        while c < seen.length do
          if !seen(c) then
            if loose != null && !(loose(c).asInstanceOf[AnyRef] eq Unset) then
              stageField(root.children(c), loose(c))
            else
              writeMissing(root.children(c), 0, 0)
          c += 1
      allStrings

  end stageMap

  /** Stages the value of a top-level column */
  private def stageField(n: Node, v: Any): Unit =
    v match
      case null | None =>
        writeMissing(n, 0, 0)
      case Some(x) =>
        stageField(n, x)
      case _ =>
        val staged =
          n match
            case leaf: LeafNode if leaf.field.repetition != Repetition.REPEATED =>
              stageLeaf(leaf, v)
            case _ =>
              false
        if !staged then
          val start = packer.writtenSize
          RecordBytes.pack(packer, v)
          in.reset(packer.writtenArray, packer.writtenSize)
          in.pos = start
          writeField(n, 0, 0)

  /**
    * Stages a value whose class has a direct path to the column; returns false for any other. The
    * classes come in the order of [[RecordBytes.pack]], since numbers match several on Scala.js.
    */
  private def stageLeaf(n: LeafNode, v: Any): Boolean =
    val d = n.field.maxDefinitionLevel
    v match
      case b: Boolean if n.kind == Kind.Bool =>
        stages(n.col).addInt(
          0,
          d,
          if b then
            1
          else
            0
        )
        true
      case i: Int =>
        addLong(n, 0, d, i.toLong)
      case l: Long =>
        addLong(n, 0, d, l)
      case s: Short =>
        addLong(n, 0, d, s.toLong)
      case b: Byte =>
        addLong(n, 0, d, b.toLong)
      case f: Float =>
        addDouble(n, 0, d, f.toDouble)
      case x: Double =>
        addDouble(n, 0, d, x)
      case s: String if n.kind == Kind.Bytes =>
        stages(n.col).addOwnBytes(0, d, s.getBytes(StandardCharsets.UTF_8))
        true
      case t: Instant if n.kind == Kind.Timestamp =>
        stages(n.col).addLong(0, d, timestamp(n, t.getEpochSecond, t.getNano.toLong))
        true
      case _ =>
        false
    end match

  end stageLeaf

  /** Stages an integer in a column whose kind takes one as is; returns false for other kinds */
  private def addLong(n: LeafNode, r: Int, d: Int, v: Long): Boolean =
    val st = stages(n.col)
    n.kind match
      case Kind.Int32 =>
        st.addInt(r, d, inRange(n, v).toInt)
        true
      case Kind.Int64 =>
        st.addLong(r, d, inRange(n, v))
        true
      case Kind.Float | Kind.Double =>
        addDouble(n, r, d, v.toDouble)
      case Kind.Timestamp =>
        // Epoch milliseconds, as Weaver reads integers into Instant
        st.addLong(r, d, timestamp(n, Math.floorDiv(v, 1000L), Math.floorMod(v, 1000L) * 1000000L))
        true
      case _ =>
        false

  /** As [[addLong]], for a floating-point number */
  private def addDouble(n: LeafNode, r: Int, d: Int, v: Double): Boolean =
    n.kind match
      case Kind.Float =>
        stages(n.col).addInt(r, d, java.lang.Float.floatToRawIntBits(v.toFloat))
        true
      case Kind.Double =>
        stages(n.col).addDouble(r, d, v)
        true
      case _ =>
        false

  /** Copies the staged row into the column writers */
  def commit(writers: Array[ColumnWriter]): Unit =
    val row = in.bytes
    var i   = 0
    while i < stages.length do
      stages(i).commit(writers(i), row)
      i += 1

  /**
    * The staged value of a top-level primitive column, after [[shred]]: null, or its physical value
    * (Boolean, Int, Long, Float, Double, or a copy of the bytes). `row` is the shredded row.
    */
  def stagedValue(col: Int, row: Array[Byte]): Any = stages(col).value(row)

  private def fail(f: ParquetField, message: String): Nothing =
    throw ParquetException(s"Cannot write column ${f.pathString}: ${message}")

  // The leaves under a field are the contiguous column indexes from its first leaf to its last
  private def nulls(n: Node, r: Int, d: Int): Unit = nulls(n.range, r, d)

  private def nulls(range: LeafRange, r: Int, d: Int): Unit =
    var col = range.first
    while col <= range.last do
      stages(col).addNull(r, d)
      col += 1

  /** A field whose key is missing from its map */
  private def writeMissing(n: Node, r: Int, d: Int): Unit =
    if n.field.repetition == Repetition.REQUIRED then
      fail(n.field, "a required value is missing")
    nulls(n, r, d)

  private def writeField(n: Node, r: Int, d: Int): Unit =
    n.field.repetition match
      case Repetition.REQUIRED =>
        if in.isNil then
          fail(n.field, "a required value is missing")
        writeValue(n, r, d)
      case Repetition.OPTIONAL =>
        if in.isNil then
          in.skipNil()
          nulls(n, r, d)
        else
          writeValue(n, r, d + 1)
      case Repetition.REPEATED =>
        if in.isNil then
          in.skipNil()
          nulls(n, r, d)
        else
          val count = arrayHeader(n.field)
          if count == 0 then
            nulls(n, r, d)
          else
            var i = 0
            while i < count do
              writeValue(n, repAt(i, r, n.field), d + 1)
              i += 1

  private inline def repAt(i: Int, r: Int, f: ParquetField): Int =
    if i == 0 then
      r
    else
      f.maxRepetitionLevel

  private def arrayHeader(f: ParquetField): Int =
    if !in.isArray then
      fail(f, s"expected an array, but got ${in.valueType}")
    in.readArrayHeader()

  private def writeValue(n: Node, r: Int, d: Int): Unit =
    n match
      case leaf: LeafNode =>
        writeLeaf(leaf, r, d)
      case s: StructNode =>
        if !in.isMap then
          fail(s.field, s"expected a struct, but got ${in.valueType}")
        writeStruct(s, r, d)
      case l: ListNode =>
        val count = arrayHeader(l.field)
        if count == 0 then
          nulls(l.repeated, r, d)
        else
          var i = 0
          while i < count do
            val rep = repAt(i, r, l.repeated.field)
            l.element match
              case Some(e) =>
                writeField(e, rep, d + 1)
              case None =>
                writeValue(l.repeated, rep, d + 1)
            i += 1
      case m: MapNode =>
        if !in.isMap then
          fail(m.field, s"expected a map, but got ${in.valueType}")
        val count = in.readMapHeader()
        if count == 0 then
          nulls(m.entries, r, d)
        else
          var i = 0
          while i < count do
            val rep = repAt(i, r, m.group.children.head)
            writeField(m.children(0), rep, d + 1)
            if m.children.length > 1 then
              writeField(m.children(1), rep, d + 1)
            else
              in.skip()
            var j = 2
            while j < m.children.length do
              writeMissing(m.children(j), rep, d + 1)
              j += 1
            i += 1
      case x: InvalidNode =>
        fail(x.field, x.message)

  private def writeStruct(s: StructNode, r: Int, d: Int): Unit =
    val count    = in.readMapHeader()
    val children = s.children
    val seen     = s.seen
    val order    = s.keyOrder
    java.util.Arrays.fill(seen, false)
    // Entries to look at again for the children that no exact key fills
    var numLoose = 0
    // Whether each key so far is the name of the child at its position
    var inOrder = true
    var i       = 0
    while i < count do
      val m     = order.find(i, in)
      val c     = m >> 1
      val exact = m >= 0 && (m & 1) == 0
      inOrder = inOrder && exact && c == i
      // A name shared loosely by several children can fill the others too, unless it came in order
      if m >= 0 && (!exact || (s.sharesLooseNames && !inOrder)) then
        s.addLoose(numLoose, c, in.pos)
        numLoose += 1
      if exact && !seen(c) then
        writeField(children(c), r, d)
        seen(c) = true
      else
        in.skip()
      i += 1
    val end = in.pos
    var j   = 0
    while j < children.length do
      if !seen(j) then
        val at = s.looseEntry(numLoose, j)
        if at >= 0 then
          in.pos = at
          writeField(children(j), r, d)
        else
          writeMissing(children(j), r, d)
      j += 1
    in.pos = end

  end writeStruct

  private def writeLeaf(n: LeafNode, r: Int, d: Int): Unit =
    val st = stages(n.col)
    n.kind match
      case Kind.Bool if in.isBoolean =>
        st.addInt(
          r,
          d,
          if in.readBoolean() then
            1
          else
            0
        )
      case Kind.Int32 | Kind.Int64 if in.isLong =>
        addLong(n, r, d, in.readLong())
      case Kind.Float | Kind.Double if in.isFloat || in.isLong =>
        addDouble(n, r, d, number())
      case Kind.Bytes if in.isString || in.isBinary =>
        val len = in.readRawHeader()
        st.addRowBytes(r, d, in.pos, len)
        in.pos += len
      case Kind.Timestamp if in.isTimestamp =>
        in.readTimestamp(ts)
        st.addLong(r, d, timestamp(n, ts(0), ts(1)))
      case Kind.Timestamp if in.isLong =>
        addLong(n, r, d, in.readLong())
      case _ =>
        val v        = in.readValue()
        val physical =
          try
            n.convert(v)
          catch
            case e: ValueConverter.Mismatch =>
              fail(n.field, e.getMessage)
        st.addConverted(r, d, physical)
    end match

  end writeLeaf

  private def number(): Double =
    if in.isFloat then
      in.readDouble()
    else
      in.readLong().toDouble

  private def inRange(n: LeafNode, v: Long): Long =
    if v < n.min || v > n.max then
      fail(n.field, s"${v} is outside the column's range ${n.min} to ${n.max}")
    v

  private def timestamp(n: LeafNode, seconds: Long, nanos: Long): Long =
    try
      n.unit match
        case TimeUnit.MILLIS =>
          Math.addExact(Math.multiplyExact(seconds, 1000L), nanos / 1000000L)
        case TimeUnit.MICROS =>
          Math.addExact(Math.multiplyExact(seconds, 1000000L), nanos / 1000L)
        case TimeUnit.NANOS =>
          Math.addExact(Math.multiplyExact(seconds, 1000000000L), nanos)
    catch
      case _: ArithmeticException =>
        val t = java.time.Instant.ofEpochSecond(seconds, nanos)
        fail(n.field, s"${t} is outside the range of TIMESTAMP(${n.unit})")

end Shredder

private object Shredder:
  /** Marks a column without a value yet, as null is a value */
  private object Unset

  /** A LIST or MAP group with a single repeated child */
  def isWrapper(g: ParquetField.Group): Boolean = g.children.size == 1 && g.children.head.isRepeated

  /**
    * True when the repeated group of a LIST wraps the element (`list.element`); false for the
    * legacy 2-level layouts, where the repeated group is the element itself
    */
  def isThreeLevelList(list: ParquetField.Group, rep: ParquetField.Group): Boolean =
    rep.children.size == 1 && rep.name != "array" && rep.name != s"${list.name}_tuple"

  def canonical(name: String): String = name.toLowerCase.filterNot(c => c == '_' || c == '-')

  /** The leaf columns under a field: first to last, inclusive */
  final class LeafRange(f: ParquetField):
    val first: Int = edgeLeaf(f, first = true)
    val last: Int  = edgeLeaf(f, first = false)

  private def edgeLeaf(f: ParquetField, first: Boolean): Int =
    f match
      case p: ParquetField.Primitive =>
        p.columnIndex
      case g: ParquetField.Group =>
        edgeLeaf(
          if first then
            g.children.head
          else
            g.children.last
          ,
          first
        )

  sealed abstract class Node(val field: ParquetField):
    lazy val range: LeafRange = LeafRange(field)

  /** The kinds of leaf with a fast path for the forms Weaver and JSON produce most */
  enum Kind:
    case Bool,
      Int32,
      Int64,
      Float,
      Double,
      Bytes,
      Timestamp,
      Other

  final class LeafNode(p: ParquetField.Primitive, val convert: wvlet.uni.msgpack.spi.Value => Any)
      extends Node(p):
    val col: Int   = p.columnIndex
    var min        = Long.MinValue
    var max        = Long.MaxValue
    var unit       = TimeUnit.MICROS
    val kind: Kind =
      (p.physicalType, p.logicalType) match
        case (PhysicalType.BOOLEAN, _) =>
          Kind.Bool
        case (PhysicalType.INT32, None) =>
          min = Int.MinValue
          max = Int.MaxValue
          Kind.Int32
        case (PhysicalType.INT32, Some(LogicalType.Integer(bits, signed))) =>
          if signed then
            min = -(1L << (bits - 1))
            max = (1L << (bits - 1)) - 1
          else
            min = 0L
            max = (1L << bits) - 1
          Kind.Int32
        case (PhysicalType.INT64, None | Some(LogicalType.Integer(_, true))) =>
          Kind.Int64
        case (PhysicalType.INT64, Some(LogicalType.Integer(64, false))) =>
          min = 0L
          Kind.Int64
        case (PhysicalType.INT64, Some(LogicalType.Timestamp(_, u))) =>
          unit = u
          Kind.Timestamp
        case (PhysicalType.FLOAT, None) =>
          Kind.Float
        case (PhysicalType.DOUBLE, None) =>
          Kind.Double
        case (PhysicalType.BYTE_ARRAY, None | Some(LogicalType.String | LogicalType.Enum)) =>
          Kind.Bytes
        case _ =>
          Kind.Other

  end LeafNode

  final class StructNode(g: ParquetField.Group, val children: Array[Node]) extends Node(g):
    // Which children the current map has filled. A field never contains itself, so one array per
    // node is enough.
    val seen: Array[Boolean] = new Array[Boolean](children.length)
    val keyOrder: KeyOrder   = KeyOrder(children.map(_.field.name))

    private val canonicals = children.map(c => canonical(c.field.name))

    /** True when a loose key matches several children, such as `userName` and `user_name` */
    val sharesLooseNames: Boolean = canonicals.distinct.length < canonicals.length

    // Entries of the current map with a loose key: the child that the key finds, and the position
    // of the value
    private var looseChild = new Array[Int](4)
    private var loosePos   = new Array[Int](4)

    def addLoose(i: Int, child: Int, pos: Int): Unit =
      if i == looseChild.length then
        looseChild = java.util.Arrays.copyOf(looseChild, i * 2)
        loosePos = java.util.Arrays.copyOf(loosePos, i * 2)
      looseChild(i) = child
      loosePos(i) = pos

    /** The value position of the first of `n` loose entries that matches the child, or -1 */
    def looseEntry(n: Int, child: Int): Int =
      var i = 0
      while i < n && canonicals(looseChild(i)) != canonicals(child) do
        i += 1
      if i < n then
        loosePos(i)
      else
        -1

  end StructNode

  /**
    * Finds the child that a map key names. It remembers the key last seen at each position of a
    * map, so rows that repeat their keys compare each key once.
    *
    * `find` returns twice the child's index, plus 1 for a loose match, or -1 when no child matches.
    */
  final class KeyOrder(names: Array[String]):
    private val exact = java.util.HashMap[String, Integer]()
    private val loose = java.util.HashMap[String, Integer]()
    // Extra room for keys without a column. Keys at later positions are looked up each time, so a
    // huge map can't grow this.
    private val keys   = java.util.Arrays.copyOf(names, names.length * 2 + 8)
    private val utf8   = keys.map(utf8Of)
    private val result = new Array[Int](keys.length)

    names
      .indices
      .foreach { i =>
        exact.putIfAbsent(names(i), i * 2)
        loose.putIfAbsent(canonical(names(i)), i * 2 + 1)
        result(i) = exact.get(names(i))
      }

    /** The child for the key at position `i` of a map */
    def find(i: Int, key: String): Int =
      // The same String object, mostly
      if i < keys.length && key == keys(i) then
        result(i)
      else
        val m = lookup(key)
        remember(i, key, null, m)
        m

    /** The child for the key that `in` is at, moving `in` to the value */
    def find(i: Int, in: MsgReader): Int =
      val start = in.pos
      if i < keys.length && utf8(i) != null && in.keyEquals(utf8(i)) then
        result(i)
      else
        in.pos = start
        val key = in.readKey()
        if key == null then
          -1
        else
          val m = lookup(key)
          remember(i, key, utf8Of(key), m)
          m

    private def lookup(key: String): Int =
      val e = exact.get(key)
      if e != null then
        e
      else
        val l = loose.get(canonical(key))
        if l != null then
          l
        else
          -1

    private def remember(i: Int, key: String, bytes: Array[Byte], m: Int): Unit =
      if i < keys.length then
        keys(i) = key
        utf8(i) = bytes
        result(i) = m

  end KeyOrder

  private def utf8Of(key: String): Array[Byte] =
    if key == null then
      null
    else
      key.getBytes(StandardCharsets.UTF_8)

  /**
    * A LIST group. `repeated` is its repeated child; `element` is the element under it in the
    * 3-level layout, or None when the repeated field is the element itself.
    */
  final class ListNode(g: ParquetField.Group, val repeated: Node, val element: Option[Node])
      extends Node(g)

  /** A MAP group; `children` are the key, value, and any other fields of its key_value group */
  final class MapNode(
      val group: ParquetField.Group,
      val entries: LeafRange,
      val children: Array[Node]
  ) extends Node(group)

  final class InvalidNode(g: ParquetField.Group, val message: String) extends Node(g)

  /**
    * One row's values of one leaf column, unboxed. A string or binary value read as is stays in the
    * row's bytes, which live until the row is committed; the stage keeps only its offset.
    */
  sealed abstract class Stage(p: ParquetField.Primitive):
    protected val maxDef: Int            = p.maxDefinitionLevel
    protected val physical: PhysicalType = p.physicalType

    /** Drops the last row's values */
    def reset(): Unit
    def addNull(r: Int, d: Int): Unit

    /** An INT32 value, a BOOLEAN (0 or 1), or the raw bits of a FLOAT */
    def addInt(r: Int, d: Int, v: Int): Unit
    def addLong(r: Int, d: Int, v: Long): Unit
    def addDouble(r: Int, d: Int, v: Double): Unit

    /** A value at `[off, off + len)` of the row's bytes */
    def addRowBytes(r: Int, d: Int, off: Int, len: Int): Unit

    /** A value in an array of its own, which the caller doesn't change */
    def addOwnBytes(r: Int, d: Int, b: Array[Byte]): Unit

    /**
      * A physical value from [[ValueConverter]], dispatched by the physical type rather than its
      * runtime class: on Scala.js every number matches `Float`
      */
    final def addConverted(r: Int, d: Int, v: Any): Unit =
      physical match
        case PhysicalType.BOOLEAN =>
          addInt(
            r,
            d,
            if v.asInstanceOf[Boolean] then
              1
            else
              0
          )
        case PhysicalType.INT32 =>
          addInt(r, d, v.asInstanceOf[Int])
        case PhysicalType.INT64 =>
          addLong(r, d, v.asInstanceOf[Long])
        case PhysicalType.FLOAT =>
          addInt(r, d, java.lang.Float.floatToRawIntBits(v.asInstanceOf[Float]))
        case PhysicalType.DOUBLE =>
          addDouble(r, d, v.asInstanceOf[Double])
        case _ =>
          addOwnBytes(r, d, v.asInstanceOf[Array[Byte]])

    /** The staged value of a non-repeated column; see [[Shredder.stagedValue]] */
    def value(row: Array[Byte]): Any

    /** Adds the staged values to `w`, with `row` the bytes the row was read from */
    def commit(w: ColumnWriter, row: Array[Byte]): Unit

  end Stage

  object Stage:
    def of(p: ParquetField.Primitive): Stage =
      if p.maxRepetitionLevel == 0 then
        SingleStage(p)
      else
        RepeatedStage(p)

  /** The stage of a column with exactly one value (or null) in each row */
  final class SingleStage(p: ParquetField.Primitive) extends Stage(p):
    private var defLevel = 0
    private var int      = 0
    private var long     = 0L
    private var double   = 0.0
    // The array of a binary value, or null when it is in the row's bytes
    private var bytes: Array[Byte] = null
    private var offset             = 0
    private var length             = 0

    // Every row sets the value again
    override def reset(): Unit = ()

    override def addNull(r: Int, d: Int): Unit = defLevel = d

    override def addInt(r: Int, d: Int, v: Int): Unit =
      defLevel = d
      int = v

    override def addLong(r: Int, d: Int, v: Long): Unit =
      defLevel = d
      long = v

    override def addDouble(r: Int, d: Int, v: Double): Unit =
      defLevel = d
      double = v

    override def addRowBytes(r: Int, d: Int, off: Int, len: Int): Unit =
      defLevel = d
      bytes = null
      offset = off
      length = len

    override def addOwnBytes(r: Int, d: Int, b: Array[Byte]): Unit =
      defLevel = d
      bytes = b
      offset = 0
      length = b.length

    override def value(row: Array[Byte]): Any =
      if defLevel < maxDef then
        null
      else
        physical match
          case PhysicalType.BOOLEAN =>
            int != 0
          case PhysicalType.INT32 =>
            int
          case PhysicalType.FLOAT =>
            java.lang.Float.intBitsToFloat(int)
          case PhysicalType.INT64 =>
            long
          case PhysicalType.DOUBLE =>
            double
          case _ =>
            java.util.Arrays.copyOfRange(bytesIn(row), offset, offset + length)

    private def bytesIn(row: Array[Byte]): Array[Byte] =
      if bytes == null then
        row
      else
        bytes

    override def commit(w: ColumnWriter, row: Array[Byte]): Unit =
      if defLevel < maxDef then
        w.addNull(0, defLevel)
      else
        physical match
          case PhysicalType.BOOLEAN =>
            w.addBoolean(0, int != 0)
          case PhysicalType.INT32 =>
            w.addInt(0, int)
          case PhysicalType.FLOAT =>
            w.addFloat(0, java.lang.Float.intBitsToFloat(int))
          case PhysicalType.INT64 =>
            w.addLong(0, long)
          case PhysicalType.DOUBLE =>
            w.addDouble(0, double)
          case _ =>
            w.addBytes(0, bytesIn(row), offset, length)
      w.endRow()

  end SingleStage

  /** The stage of a column inside a list or a map */
  final class RepeatedStage(p: ParquetField.Primitive) extends Stage(p):
    private val reps    = IntBuf(4)
    private val defs    = IntBuf(4)
    private val ints    = IntBuf(4)
    private val longs   = LongBuf(4)
    private val doubles = DoubleBuf(4)
    // Offsets in the row's bytes, or -1 - the offset in `bytes` for a value of its own
    private val offsets = IntBuf(4)
    private val lengths = IntBuf(4)
    private val bytes   = ByteBuf(16)

    override def reset(): Unit =
      reps.reset()
      defs.reset()
      ints.reset()
      longs.reset()
      doubles.reset()
      offsets.reset()
      lengths.reset()
      bytes.reset()

    private inline def levels(r: Int, d: Int): Unit =
      reps.add(r)
      defs.add(d)

    override def addNull(r: Int, d: Int): Unit = levels(r, d)

    override def addInt(r: Int, d: Int, v: Int): Unit =
      levels(r, d)
      ints.add(v)

    override def addLong(r: Int, d: Int, v: Long): Unit =
      levels(r, d)
      longs.add(v)

    override def addDouble(r: Int, d: Int, v: Double): Unit =
      levels(r, d)
      doubles.add(v)

    override def addRowBytes(r: Int, d: Int, off: Int, len: Int): Unit =
      levels(r, d)
      offsets.add(off)
      lengths.add(len)

    override def addOwnBytes(r: Int, d: Int, b: Array[Byte]): Unit =
      levels(r, d)
      offsets.add(-1 - bytes.size)
      lengths.add(b.length)
      bytes.write(b, 0, b.length)

    override def value(row: Array[Byte]): Any =
      throw IllegalStateException(s"${p.pathString} can have several values in a row")

    override def commit(w: ColumnWriter, row: Array[Byte]): Unit =
      // One dispatch per column rather than per value
      physical match
        case PhysicalType.BOOLEAN =>
          commitEach(w, (r, i) => w.addBoolean(r, ints(i) != 0))
        case PhysicalType.INT32 =>
          commitEach(w, (r, i) => w.addInt(r, ints(i)))
        case PhysicalType.FLOAT =>
          commitEach(w, (r, i) => w.addFloat(r, java.lang.Float.intBitsToFloat(ints(i))))
        case PhysicalType.INT64 =>
          commitEach(w, (r, i) => w.addLong(r, longs(i)))
        case PhysicalType.DOUBLE =>
          commitEach(w, (r, i) => w.addDouble(r, doubles(i)))
        case _ =>
          commitEach(
            w,
            (r, i) =>
              val off = offsets(i)
              if off >= 0 then
                w.addBytes(r, row, off, lengths(i))
              else
                w.addBytes(r, bytes.array, -1 - off, lengths(i))
          )
      w.endRow()

    /** Calls `add` with the repetition level and the index of each value, and adds the nulls */
    private inline def commitEach(w: ColumnWriter, inline add: (Int, Int) => Unit): Unit =
      var vi = 0
      var j  = 0
      while j < reps.size do
        if defs(j) < maxDef then
          w.addNull(reps(j), defs(j))
        else
          add(reps(j), vi)
          vi += 1
        j += 1

  end RepeatedStage

end Shredder
