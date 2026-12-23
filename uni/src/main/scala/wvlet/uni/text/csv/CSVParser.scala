/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.text.csv

import wvlet.uni.text.Span
import wvlet.uni.text.parser.TextParseException

import scala.collection.immutable.ArraySeq

/**
  * One parsed line of a CSV file
  *
  * @param values
  *   the field texts, with escapes decoded
  * @param nulls
  *   whether each field matched the null string, or null when none did. It may be shorter than the
  *   record.
  * @param line
  *   the 1-origin line where the record starts
  */
private[csv] final class CSVRecord(
    val values: IndexedSeq[String],
    nulls: Array[Boolean] | Null,
    val line: Int
):
  def size: Int = values.size

  def isNull(i: Int): Boolean = nulls != null && i < nulls.nn.length && nulls.nn(i)

  /**
    * The values with missing ones as empty strings
    */
  def valuesOrEmpty: IndexedSeq[String] =
    if nulls == null then
      values
    else
      ArraySeq.tabulate(size) { i =>
        if isNull(i) then
          ""
        else
          values(i)
      }

end CSVRecord

/**
  * A pull parser over text chunks. It copies runs of plain characters from the current chunk and
  * pulls the next chunk when it runs out, so fields, quotes, and `\r\n` may span chunks.
  */
private[csv] final class CSVParser(format: CSVFormat, chunks: Iterator[String]):
  private val delimiter = format.delimiter
  private val quote     = format.quote
  private val style     = format.escapeStyle
  private val lenient   = format.lenient

  // The characters that end a run of plain text in an unquoted field, besides line breaks. A stray
  // quote ends one only where it is an error, and the delimiter stands in when there is no other.
  private val unquotedStop: Char =
    style match
      case CSVEscapeStyle.Quoted if !lenient =>
        quote
      case CSVEscapeStyle.Backslash =>
        '\\'
      case _ =>
        delimiter

  private var chunk: Array[Char]                     = Array.emptyCharArray
  private var idx: Int                               = 0
  private var resumeChunks: List[(Array[Char], Int)] = Nil
  private var offset: Long                           = 0L
  private var line: Int                              = 1
  private var column: Int                            = 1
  private var started                                = false

  // The field count every record must have, set by the first record (or the columns)
  private var expectedFields: Int =
    if format.columns.nonEmpty && !format.hasHeader then
      format.columns.size
    else
      -1

  private val value     = java.lang.StringBuilder()
  private val raw       = java.lang.StringBuilder()
  private val quotedRaw = java.lang.StringBuilder()

  // The fields of the current record. A record takes over the array of values when it is full, so the
  // next one starts at that size. The null flags are allocated for a record that has a null.
  private var values: Array[String]        = new Array[String](8)
  private var nulls: Array[Boolean] | Null = null
  private var fieldCount: Int              = 0

  // Whether the last field read any characters, to tell a blank line from an empty field
  private var fieldHadContent = false

  import CSVParser.Delim
  import CSVParser.EOL
  import CSVParser.EOF

  private def fill(): Boolean =
    while idx >= chunk.length && (resumeChunks.nonEmpty || chunks.hasNext) do
      if resumeChunks.nonEmpty then
        val (c, i) = resumeChunks.head
        resumeChunks = resumeChunks.tail
        chunk = c
        idx = i
      else
        chunk = chunks.next().toCharArray
        idx = 0
    idx < chunk.length

  private def pushBack(text: String, atLine: Int, atColumn: Int, atOffset: Long): Unit =
    if idx < chunk.length then
      resumeChunks = (chunk, idx) :: resumeChunks
    chunk = text.toCharArray
    idx = 0
    line = atLine
    column = atColumn
    offset = atOffset

  private def peek: Int =
    if fill() then
      chunk(idx)
    else
      -1

  private def advance(): Int =
    if !fill() then
      -1
    else
      val c = chunk(idx)
      idx += 1
      offset += 1
      if c == '\n' then
        line += 1
        column = 1
      else if c == '\r' && peek != '\n' then
        line += 1
        column = 1
      else
        column += 1
      c

  private def error(message: String, atLine: Int, atColumn: Int, atOffset: Long): Nothing =
    val off = atOffset.min(Int.MaxValue.toLong).toInt
    throw TextParseException(s"${message} (line ${atLine}, column ${atColumn})", off, Span.at(off))

  private def error(message: String): Nothing = error(message, line, column, offset)

  /**
    * Read the next record, or null at the end of input. Blank lines are skipped.
    */
  def nextRecord(): CSVRecord | Null =
    if !started then
      started = true
      if peek == '﻿' then
        // Skip the byte order mark without counting it as a column
        idx += 1
        offset += 1

    var result: CSVRecord | Null = null
    var done                     = false
    while !done do
      if peek == -1 then
        done = true
      else
        val startLine = line
        fieldCount = 0
        nulls = null
        var term = Delim
        while term == Delim do
          term = readField()
        // In a one-column file, an empty line is a missing value, not a blank line
        val blank = fieldCount == 1 && !fieldHadContent && expectedFields != 1
        if !blank then
          checkFieldCount(startLine)
          result = takeRecord(startLine)
          done = true
    result

  end nextRecord

  private def takeRecord(startLine: Int): CSVRecord =
    val n      = fieldCount
    val fields =
      if values.length == n then
        values
      else
        java.util.Arrays.copyOf(values, n)
    values = new Array[String](n)
    CSVRecord(ArraySeq.unsafeWrapArray(fields), nulls, startLine)

  private def checkFieldCount(startLine: Int): Unit =
    if expectedFields < 0 then
      expectedFields = fieldCount
    else if fieldCount != expectedFields && !format.raggedRows then
      error(
        s"Expected ${expectedFields} fields, but found ${fieldCount}. Use withRaggedRows to accept rows of different lengths",
        startLine,
        1,
        offset
      )

  private def endField(text: String, isNull: Boolean): Unit =
    val i = fieldCount
    if i == values.length then
      values = java.util.Arrays.copyOf(values, i * 2)
    values(i) = text
    if isNull then
      val flags = nulls
      if flags == null then
        nulls = new Array[Boolean](values.length)
      else if flags.length <= i then
        nulls = java.util.Arrays.copyOf(flags, values.length)
      nulls.nn(i) = true
    fieldCount = i + 1

  // `substring` would share the whole chunk with the field on Scala Native
  private def textOf(start: Int, end: Int): String = String(chunk, start, end - start)

  private def takeText(sb: java.lang.StringBuilder): String =
    val text = sb.toString
    sb.setLength(0)
    text

  private def matchesNull(text: String): Boolean =
    format.nullString match
      case Some(n) =>
        text == n
      case None =>
        false

  /**
    * The end of the run in the current chunk that starts at `from` and holds no line break, `a`, or
    * `b`. It is the chunk length when the run may continue in the next chunk.
    */
  private def runEnd(from: Int, a: Char, b: Char): Int =
    val text = chunk
    val n    = text.length
    // Letters and digits sort after the usual stop characters, so one comparison passes them
    val maxStop = a.max(b).max('\r')
    var i       = from
    while i < n && {
        val c = text(i)
        c > maxStop || (c != a && c != b && c != '\n' && c != '\r')
      }
    do
      i += 1
    i

  /**
    * Move to `end` in the current chunk, over text without line breaks
    */
  private def skipTo(end: Int): Unit =
    val n = end - idx
    idx = end
    offset += n
    column += n

  private def consumeLineBreak(): Unit =
    val c = advance()
    if c == '\r' && peek == '\n' then
      advance()

  /**
    * Read a field and its terminator
    */
  private def readField(): Int =
    style match
      case CSVEscapeStyle.Quoted if peek == quote =>
        readQuotedField()
      case CSVEscapeStyle.Backslash =>
        readBackslashField()
      case _ =>
        readUnquotedField()

  private def terminator(c: Int): Int =
    if c == delimiter then
      advance()
      Delim
    else if c == '\n' || c == '\r' then
      consumeLineBreak()
      EOL
    else
      EOF

  private def isTerminator(c: Int): Boolean = c == delimiter || c == '\n' || c == '\r' || c == -1

  private def readUnquotedField(): Int =
    fill()
    val start = idx
    val end   = runEnd(start, delimiter, unquotedStop)
    val text  =
      if end < chunk.length then
        skipTo(end)
        textOf(start, end)
      else
        // The field may continue in the next chunk
        var continues = true
        while continues && fill() do
          val e = runEnd(idx, delimiter, unquotedStop)
          value.append(chunk, idx, e - idx)
          skipTo(e)
          continues = e == chunk.length
        takeText(value)
    val c = peek
    if !isTerminator(c) then
      error(
        s"A quote (${quote}) inside an unquoted field. Quote the whole field and double the quotes inside it, or use withLenient to read it as text"
      )
    fieldHadContent = !text.isEmpty
    endField(text, matchesNull(text))
    terminator(c)

  private def readQuotedField(): Int =
    fieldHadContent = true
    val start = idx + 1
    val end   = runEnd(start, quote, quote)
    // The common case: one run, with the closing quote and the terminator in the same chunk
    if end + 1 < chunk.length && chunk(end) == quote && isTerminator(chunk(end + 1)) then
      endField(textOf(start, end), false)
      skipTo(end + 1)
      terminator(chunk(idx))
    else
      readLongQuotedField()

  /**
    * Read a quoted field that holds line breaks or doubled quotes, spans chunks, or is malformed
    */
  private def readLongQuotedField(): Int =
    val qLine   = line
    val qColumn = column
    val qOffset = offset
    if lenient then
      quotedRaw.setLength(0)
      quotedRaw.append(quote)
    advance()
    var closed = false
    var eof    = false
    while !closed && !eof do
      if fill() then
        val end = runEnd(idx, quote, quote)
        value.append(chunk, idx, end - idx)
        if lenient then
          quotedRaw.append(chunk, idx, end - idx)
        skipTo(end)
      val c = advance()
      if c == -1 then
        if !lenient then
          error("Unclosed quote. Use withLenient to read it as text", qLine, qColumn, qOffset)
        eof = true
      else
        if lenient then
          quotedRaw.append(c.toChar)
        if c == quote then
          if peek == quote then
            if lenient then
              quotedRaw.append(quote)
            advance()
            value.append(quote)
          else
            closed = true
        else
          value.append(c.toChar)
    val next = peek
    if eof || !isTerminator(next) then
      if !lenient then
        error(
          "Expected a delimiter or a line break after the closing quote. Use withLenient to read the field as text"
        )
      value.setLength(0)
      pushBack(takeText(quotedRaw), qLine, qColumn, qOffset)
      readUnquotedField()
    else
      endField(takeText(value), false)
      terminator(next)

  end readLongQuotedField

  private def readBackslashField(): Int =
    fill()
    val start = idx
    val end   = runEnd(start, delimiter, unquotedStop)
    if end < chunk.length && chunk(end) != '\\' then
      val text = textOf(start, end)
      skipTo(end)
      fieldHadContent = !text.isEmpty
      endField(text, matchesNull(text))
      terminator(chunk(idx))
    else
      readEscapedField()

  /**
    * Read a field that holds backslash escapes or reaches the end of the chunk
    */
  private def readEscapedField(): Int =
    raw.setLength(0)
    var c = peek
    while !isTerminator(c) do
      if c == '\\' then
        advance()
        raw.append('\\')
        val e = advance()
        if e == -1 then
          if !lenient then
            error("A backslash at the end of input. Use withLenient to read it as text")
          value.append('\\')
        else
          raw.append(e.toChar)
          value.append(CSVParser.unescape(e.toChar))
      else
        val end = runEnd(idx, delimiter, unquotedStop)
        raw.append(chunk, idx, end - idx)
        value.append(chunk, idx, end - idx)
        skipTo(end)
      c = peek
    fieldHadContent = raw.length > 0
    endField(takeText(value), matchesNull(takeText(raw)))
    terminator(c)

end CSVParser

private[csv] object CSVParser:
  // Field terminators
  final val Delim = 0
  final val EOL   = 1
  final val EOF   = 2

  def unescape(c: Char): Char =
    c match
      case 'n' =>
        '\n'
      case 't' =>
        '\t'
      case 'r' =>
        '\r'
      case 'b' =>
        '\b'
      case 'f' =>
        '\f'
      case 'v' =>
        '\u000b'
      case other =>
        other
