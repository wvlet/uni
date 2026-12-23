/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.text.csv

import wvlet.uni.text.parser.TextParseException

/**
  * Finds the delimiter that splits the first records of a sample into the same number of fields
  */
private[csv] object DelimiterDetector:
  private final val MaxRecords = 100

  // In order of preference. The comma is last, because it is also common inside values ("1,5;2,5")
  private val candidates = Seq('\t', '|', ';', ',')

  def detect(format: CSVFormat, sample: String): Option[Char] =
    val text = sample.take(CSVFormat.fileChunkSize)
    // A strict parse comes first, because its errors rule out wrong delimiters
    find(format.noLenient(), text).orElse {
      if format.lenient then
        find(format, text)
      else
        None
    }

  private def find(format: CSVFormat, text: String): Option[Char] = candidates
    .filter { c =>
      format.escapeStyle != CSVEscapeStyle.Quoted || c != format.quote
    }
    .map(c => c -> matchingRecords(format.withDelimiter(c), text))
    .filter(_._2 > 0)
    .maxByOption(_._2)
    .map(_._1)

  /**
    * The number of records with the expected number of fields, or 0 if that is a single field or
    * most records differ
    */
  private def matchingRecords(format: CSVFormat, text: String): Int =
    val counts = fieldCounts(format.withRaggedRows(), text)
    // The sample may end in the middle of a record
    val complete =
      if counts.size > 1 && !text.endsWith("\n") && !text.endsWith("\r") then
        counts.init
      else
        counts
    val expected =
      if format.columns.nonEmpty && !format.hasHeader then
        format.columns.size
      else
        complete.headOption.getOrElse(0)
    val matching = complete.count(_ == expected)
    if expected < 2 || matching * 2 <= complete.size then
      0
    else
      matching

  /**
    * The field counts of the first records, up to the first error
    */
  private def fieldCounts(format: CSVFormat, text: String): IndexedSeq[Int] =
    val parser = CSVParser(format, Iterator.single(text))
    val counts = IndexedSeq.newBuilder[Int]
    try
      var n      = 0
      var record = parser.nextRecord()
      while record != null && n < MaxRecords do
        counts += record.nn.size
        n += 1
        record = parser.nextRecord()
    catch
      case _: TextParseException =>
    counts.result()

end DelimiterDetector
