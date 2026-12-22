package wvlet.uni.cloud.delta

import wvlet.uni.cloud.iceberg.IcebergDeletes
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.json.JSON.*
import wvlet.uni.util.Sha256

/**
  * Reads the deletion vectors of a Delta table: roaring bitmaps of deleted row positions, inline in
  * the log or in files that several vectors share. The log and the files are untrusted input.
  */
private[cloud] object DeltaDeletionVector:

  /**
    * The most rows the vectors of one table may delete. Positions take 8 bytes each, so this is 2
    * GiB, as the default of `ParquetReadOptions.maxDecodedBytes`
    */
  val MaxDeletedRows: Long = 1L << 28

  /** The magic number of the format that preceded the one the protocol specifies */
  private val OldMagic = 1681511376

  /** A live data file (its resolved path), and the descriptor and row count its `add` has */
  case class DataFile(path: String, descriptor: JSONObject, numRecords: Option[Long])

  /** The vector files to fetch, and the deleted positions by data file, from the files' bytes */
  case class Pending(
      paths: IndexedSeq[String],
      positions: IndexedSeq[Array[Byte]] => Map[String, Array[Long]]
  )

  /**
    * Checks the descriptors of a table, before anything is fetched or decoded. `relative` resolves
    * a path below the table root, and `absolute` a URI.
    */
  def plan(
      tableRoot: String,
      files: IndexedSeq[DataFile],
      relative: String => String,
      absolute: String => String
  ): Pending =
    val vectors = files.map(FileVector(_, relative, absolute))
    val total   = vectors.map(_.cardinality).sum
    if total > MaxDeletedRows then
      throw ParquetException(
        s"The deletion vectors of ${tableRoot} delete ${total} rows, and Uni reads tables with up to ${MaxDeletedRows}. Rewrite the table's files with OPTIMIZE or REORG TABLE ... APPLY (PURGE)"
      )
    val paths = vectors.flatMap(_.path).distinct
    Pending(
      paths,
      bytes =>
        val byPath = paths.zip(bytes).toMap
        vectors
          .map(v => v.file.path -> v.positions(byPath))
          .filter((_, positions) => positions.nonEmpty)
          .toMap
    )

  private class FileVector(
      val file: DataFile,
      relative: String => String,
      absolute: String => String
  ):
    private val storageType    = string("storageType")
    private val pathOrInlineDv = string("pathOrInlineDv")
    private val size           = long("sizeInBytes")
    val cardinality: Long      = long("cardinality")

    if cardinality > MaxDeletedRows then
      fail(s"it deletes ${cardinality} rows, more than ${MaxDeletedRows}")

    file
      .numRecords
      .foreach { n =>
        if cardinality > n then
          fail(s"it deletes ${cardinality} rows of a file with ${n}")
      }

    /** The file that holds the vector; None for an inline one */
    val path: Option[String] =
      storageType match
        case "i" =>
          None
        case "u" =>
          Some(relative(relativePath))
        case "p" =>
          if !pathOrInlineDv.contains("://") && !pathOrInlineDv.startsWith("file:") then
            fail("its path is not an absolute URI")
          Some(absolute(pathOrInlineDv))
        case other =>
          fail(s"Uni doesn't support the storage type '${other}'")

    def positions(files: Map[String, Array[Byte]]): Array[Long] =
      val result =
        path match
          case Some(p) =>
            onDisk(files(p), p)
          case None =>
            inlined()
      if result.length != cardinality then
        fail(s"it has ${result.length} positions, not ${cardinality}")
      // Positions are sorted
      file
        .numRecords
        .foreach { n =>
          if result.nonEmpty && result.last >= n then
            fail(s"it deletes row ${result.last} of a file with ${n} rows")
        }
      result

    private def onDisk(bytes: Array[Byte], path: String): Array[Long] =
      val offset = long("offset")
      if bytes.isEmpty || bytes(0) != 1 then
        fail(s"${path} is not a deletion vector file of version 1")
      if offset < 1 then
        fail(s"bad offset ${offset}")
      if offset <= bytes.length - 8 then
        checkFormat(bytes, offset.toInt + 4)
      // sizeInBytes leaves out the length before the bitmap and the checksum after it
      try
        IcebergDeletes.deletionVector(bytes, offset, size + 8, path, cardinality)
      catch
        case e: ParquetException =>
          fail(e.getMessage)

    private def inlined(): Array[Long] =
      val bytes = Z85.decode(pathOrInlineDv).getOrElse(fail("its inline data is not Z85 text"))
      // Z85 encodes groups of 4 bytes, so the data may end with padding
      if size > bytes.length || bytes.length - size > 3 then
        fail(s"its inline data has ${bytes.length} bytes, not ${size}")
      if size >= 4 then
        checkFormat(bytes, 0)
      IcebergDeletes.bitmapPositions(bytes, 0, size.toInt, cardinality, fail)

    /** Names the older format, whose magic number was written in either byte order */
    private def checkFormat(b: Array[Byte], at: Int): Unit =
      val magic =
        (b(at) & 0xff) |
          ((b(at + 1) & 0xff) << 8) |
          ((b(at + 2) & 0xff) << 16) |
          ((b(at + 3) & 0xff) << 24)
      if magic == OldMagic || Integer.reverseBytes(magic) == OldMagic then
        fail(s"Uni doesn't support its older bitmap format (magic number ${OldMagic})")

    /** `{prefix}/deletion_vector_{uuid}.bin`, or without the folder when there is no prefix */
    private def relativePath: String =
      val (prefix, id) = pathOrInlineDv.splitAt(pathOrInlineDv.length - 20)
      val hex          = Sha256.toHex(
        Z85.decode(id).filter(_.length == 16).getOrElse(fail("its file name is not a Z85 UUID"))
      )
      val uuid = Seq((0, 8), (8, 12), (12, 16), (16, 20), (20, 32))
        .map((from, until) => hex.substring(from, until))
        .mkString("-")
      val name = s"deletion_vector_${uuid}.bin"
      if prefix.isEmpty then
        name
      else
        s"${prefix}/${name}"

    private def string(key: String): String =
      file.descriptor.get(key) match
        case Some(JSONString(s)) =>
          s
        case _ =>
          fail(s"its descriptor has no ${key}")

    private def long(key: String): Long =
      file.descriptor.get(key) match
        case Some(JSONLong(v)) if v >= 0 =>
          v
        case Some(v) =>
          fail(s"its descriptor has a bad ${key}: ${v.toJSON}")
        case None =>
          fail(s"its descriptor has no ${key}")

    private def fail(msg: String): Nothing =
      throw ParquetException(
        s"Can't read the deletion vector ${DeltaLog.uniqueId(file.descriptor).take(100)} of ${file
            .path}: ${msg}"
      )

  end FileVector

  /** The Base85 variant of ZeroMQ, which Delta writes UUIDs and inline vectors in */
  private[cloud] object Z85:
    private val Chars =
      "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ.-:+=^!/*?&<>()[]{}@%$#"

    private val Values: Array[Int] =
      val a = Array.fill(128)(-1)
      Chars.zipWithIndex.foreach((c, i) => a(c) = i)
      a

    /** The bytes of 5-character groups, each 4 big-endian bytes; None for text that isn't Z85 */
    def decode(s: String): Option[Array[Byte]] =
      val out   = new Array[Byte](s.length / 5 * 4)
      var valid = s.length % 5 == 0
      var group = 0
      while valid && group < s.length / 5 do
        var v = 0L
        var i = 0
        while i < 5 do
          val c     = s.charAt(group * 5 + i)
          val digit =
            if c < 128 then
              Values(c)
            else
              -1
          if digit < 0 then
            valid = false
          v = v * 85 + digit
          i += 1
        if v > 0xffffffffL then
          valid = false
        i = 0
        while i < 4 do
          out(group * 4 + i) = (v >>> (24 - 8 * i)).toByte
          i += 1
        group += 1
      Option.when(valid)(out)

    def encode(bytes: Array[Byte]): String =
      val padded = java.util.Arrays.copyOf(bytes, (bytes.length + 3) / 4 * 4)
      padded
        .grouped(4)
        .map { g =>
          val v = g.foldLeft(0L)((acc, b) => (acc << 8) | (b & 0xff))
          Iterator.iterate(v)(_ / 85).take(5).map(x => Chars((x % 85).toInt)).mkString.reverse
        }
        .mkString

  end Z85

end DeltaDeletionVector
