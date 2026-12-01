package wvlet.uni.cloud.parquet.column

import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.format.PageHeader
import wvlet.uni.io.CRC32

private[column] object PageChecksum:
  /**
    * Fails when the page's header carries a CRC that the page's bytes as stored, at [start, start +
    * header.compressedSize) of `buf`, don't have. For every page type the CRC covers exactly these
    * bytes, after compression and without the header; the levels of a data page v2 are among them.
    */
  def verify(
      field: ParquetField.Primitive,
      header: PageHeader,
      buf: Array[Byte],
      start: Int
  ): Unit = header
    .crc
    .foreach { expected =>
      val actual = CRC32.compute(buf, start, header.compressedSize)
      if actual != expected then
        throw ParquetException.corrupt(
          s"a ${header.pageType} of column ${field.pathString} has CRC ${hex(
              actual
            )}, but its header says ${hex(expected)}"
        )
    }

  private def hex(crc: Int): String = s"0x${Integer.toHexString(crc)}"
