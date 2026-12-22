package wvlet.uni.cloud

import wvlet.uni.cloud.delta.DeltaDeletionVector
import wvlet.uni.cloud.iceberg.Avro
import wvlet.uni.cloud.iceberg.IcebergDeletes
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.plazma.MPC1
import wvlet.uni.cloud.plazma.MPC1Compression
import wvlet.uni.cloud.plazma.MPC1Exception
import wvlet.uni.cloud.plazma.MPC1WriteOptions
import wvlet.uni.json.JSON.*
import wvlet.uni.msgpack.spi.Value.*
import wvlet.uni.test.UniTest

/**
  * Fuzz the readers of table metadata and row files from untrusted buckets: Avro manifests, Iceberg
  * and Delta deletion vectors, and MPC1 files. Corrupt input fails with the reader's own exception.
  */
class ReaderFuzzTest extends UniTest:

  override protected def fuzzConfig = super
    .fuzzConfig
    .withIterations(2000)
    .withCorpusDir("uni/src/test/resources/fuzz")

  private val manifestSchema =
    """{"type":"record","name":"m","fields":[
      |{"name":"path","type":"string"},{"name":"n","type":"long"},
      |{"name":"parts","type":{"type":"array","items":{"type":"record","name":"p","fields":[
      |{"name":"lo","type":["null","bytes"]},{"name":"hi","type":["null","bytes"]}]}}},
      |{"name":"props","type":{"type":"map","values":"string"}},
      |{"name":"kind","type":{"type":"enum","name":"k","symbols":["DATA","DELETES"]}},
      |{"name":"id","type":{"type":"fixed","name":"u","size":4}},
      |{"name":"next","type":["null","m"]}]}""".stripMargin

  private def manifest(i: Int): Map[String, Any] = Map(
    "path"  -> s"s3://b/t/data/${i}.parquet",
    "n"     -> (i * 1000L),
    "parts" -> IndexedSeq(Map("lo" -> Array[Byte](1, 2), "hi" -> null)),
    "props" -> Map("a" -> "b"),
    "kind"  -> "DATA",
    "id"    -> Array[Byte](0, 1, 2, i.toByte),
    "next"  -> null
  )

  test("Avro reader rejects corrupt files with ParquetException") {
    fuzz("avro-read")
      .withSeedBytes(
        Avro.write(manifestSchema, Seq("k" -> "v"), (0 until 3).map(manifest)),
        Avro.write("\"long\"", Nil, Seq(1L, 2L, 3L)),
        Avro.write("""{"type":"array","items":"null"}""", Nil, Seq(Seq(null, null)))
      )
      .withExpectedCases { case _: ParquetException =>
      } { bytes =>
        Avro.read(bytes, "t.avro")
      }
  }

  test("deletion vector reader rejects corrupt blobs with ParquetException") {
    val positions = Array(0L, 1L, 2L, 3L, 100L, 70_000L, 1L << 33)
    fuzz("deletion-vector")
      .withSeedBytes(
        IcebergDeletes.deletionVectorBlob(positions),
        IcebergDeletes.deletionVectorBlob((0L until 5000L).toArray),
        IcebergDeletes.deletionVectorBlob((0L until 100_000L by 3).toArray)
      )
      .withExpectedCases { case _: ParquetException =>
      } { bytes =>
        // The checksum covers the bitmap, so recompute it to reach the decoder
        val len = bytes.length - 4
        if len >= 8 then
          val crc = wvlet.uni.io.CRC32.compute(bytes, 4, len - 4)
          (0 until 4).foreach(i => bytes(len + i) = (crc >>> (24 - 8 * i)).toByte)
        IcebergDeletes.deletionVector(bytes, 0, bytes.length, "t.puffin", 50_000)
      }
  }

  test("Delta deletion vector reader rejects corrupt vectors with ParquetException") {
    def fields(kvs: (String, JSONValue)*): JSONObject = JSONObject(kvs)
    def read(dv: JSONObject, file: Array[Byte]): Unit =
      val pending = DeltaDeletionVector.plan(
        "t/",
        IndexedSeq(DeltaDeletionVector.DataFile("t/a.parquet", dv, Some(200_000L))),
        p => p,
        p => p
      )
      pending.positions(pending.paths.map(_ => file))
    val positions = Seq(
      Array(0L, 1L, 2L, 3L, 100L, 70_000L),
      (0L until 5000L).toArray,
      (0L until 100_000L by 3).toArray
    )
    // The first byte picks the storage and the next two the cardinality; the rest is the vector
    fuzz("delta-deletion-vector")
      .withSeedBytes(
        positions.flatMap { p =>
          val blob = IcebergDeletes.deletionVectorBlob(p)
          val n    = Array((p.length >>> 8).toByte, p.length.toByte)
          Seq(
            Array[Byte](0) ++ n ++ blob.slice(4, blob.length - 4),
            Array[Byte](1) ++ n ++ Array[Byte](1) ++ blob,
            Array[Byte](2) ++ n ++
              DeltaDeletionVector.Z85.encode(blob.slice(4, blob.length - 4)).getBytes("UTF-8")
          )
        }*
      )
      .withExpectedCases { case _: ParquetException =>
      } { bytes =>
        if bytes.length >= 3 then
          val cardinality = JSONLong(((bytes(1) & 0xff) << 8) | (bytes(2) & 0xff))
          val rest        = bytes.drop(3)
          bytes(0) & 3 match
            case 0 =>
              read(
                fields(
                  "storageType"    -> JSONString("i"),
                  "pathOrInlineDv" -> JSONString(DeltaDeletionVector.Z85.encode(rest)),
                  "sizeInBytes"    -> JSONLong(rest.length),
                  "cardinality"    -> cardinality
                ),
                rest
              )
            case 1 =>
              // The checksum covers the bitmap, so recompute it to reach the decoder
              val end = rest.length - 4
              if end >= 9 then
                val crc = wvlet.uni.io.CRC32.compute(rest, 5, end - 5)
                (0 until 4).foreach(i => rest(end + i) = (crc >>> (24 - 8 * i)).toByte)
              read(
                fields(
                  "storageType"    -> JSONString("p"),
                  "pathOrInlineDv" -> JSONString("file:/t/dv.bin"),
                  "offset"         -> JSONLong(1),
                  "sizeInBytes"    -> JSONLong(math.max(0, rest.length - 9)),
                  "cardinality"    -> cardinality
                ),
                rest
              )
            case _ =>
              // Any text as inline data or a file name
              val text = String(rest, "UTF-8")
              read(
                fields(
                  "storageType" ->
                    JSONString(
                      if (bytes(0) & 4) == 0 then
                        "i"
                      else
                        "u"
                    ),
                  "pathOrInlineDv" -> JSONString(text),
                  "offset"         -> JSONLong(1),
                  "sizeInBytes"    -> JSONLong(text.length / 5 * 4),
                  "cardinality"    -> cardinality
                ),
                rest
              )
          end match
      }
  }

  test("MPC1 reader rejects corrupt files with MPC1Exception") {
    def file(compression: MPC1Compression): Array[Byte] =
      val w = MPC1.newWriter(MPC1WriteOptions().withCompression(compression))
      w.addRow("a" -> LongValue(1), "b" -> StringValue("x"), "c" -> DoubleValue(1.5))
      w.addRow("a" -> ArrayValue(IndexedSeq(LongValue(1), NilValue)), "d" -> BooleanValue(true))
      w.addRow("b" -> MapValue(Map(StringValue("k") -> LongValue(2))))
      w.toByteArray
    fuzz("mpc1-read")
      .withSeedBytes(file(MPC1Compression.NONE))
      .withExpectedCases { case _: MPC1Exception =>
      } { bytes =>
        val f = MPC1.open(bytes)
        try
          f.readRows().foreach(_ => ())
          f.countRows()
          f.columnNames
            .foreach { n =>
              f.columnType(n)
              f.readColumn(n).foreach(_ => ())
              f.readLongs(n)
              f.readDoubles(n)
              f.readBooleans(n)
              f.readStrings(n)
              f.readBinaries(n)
            }
        finally
          f.close()
      }
  }

end ReaderFuzzTest
