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
package wvlet.uni.json

import wvlet.uni.log.LogSupport

import scala.annotation.switch
import scala.annotation.tailrec

object JSONToken:
  @inline
  final val LBracket = '{'

  @inline
  final val RBracket = '}'

  @inline
  final val Comma = ','

  @inline
  final val DoubleQuote = '"'

  @inline
  final val Colon = ':'

  @inline
  final val Minus = '-'

  @inline
  final val Plus = '+'

  @inline
  final val Dot = '.'

  @inline
  final val Exp = 'e'

  @inline
  final val ExpL = 'E'

  @inline
  final val LSquare = '['

  @inline
  final val RSquare = ']'

  @inline
  final val WS = ' '

  @inline
  final val WS_T = '\t'

  @inline
  final val WS_N = '\n'

  @inline
  final val WS_R = '\r'

  @inline
  final val Slash = '/'

  @inline
  final val BackSlash = '\\'

end JSONToken

object JSONScanner:
  @inline
  final val DATA = 1

  @inline
  final val OBJECT_START = 2

  @inline
  final val OBJECT_KEY = 3

  @inline
  final val OBJECT_END = 4

  @inline
  final val ARRAY_START = 5

  @inline
  final val ARRAY_END = 6

  @inline
  final val SEPARATOR = 7

  final val MaxDepth = 512

  private[json] def scan(s: JSONSource): Unit = scan(s, new NullJSONContext(isObject = true))

  def scan[J](s: JSONSource, handler: JSONHandler[J]): Unit =
    val scanner = new JSONScanner(s, handler)
    scanner.scan

  // Scan any json value
  def scanAny[J](s: JSONSource, ctx: JSONContext[J]): J =
    val scanner = new JSONScanner(s, ctx)
    scanner.scanAny(ctx)

  // 2-bit vector of utf8 character length table
  // Using the first 4-bits of an utf8 string
  private[json] final val utf8CharLenTable: Long =
    var l: Long = 0L
    for i <- 0 until 16 do
      val code = i << 4
      val len  = utf8CharLen(code)
      if len > 0 then
        l = l | (len << (i * 2))
    l

  // Check the valid utf8 by using the first 5-bits of utf8 string
  private[json] final val validUtf8BitVector: Long =
    var l: Long = 0L
    for i <- 0 until 32 do
      val code = i << 3
      val len  = utf8CharLen(code)
      if (len == 0 && code >= 0x20) || len >= 0 then
        l = l | (1L << i)
    l

  private[json] final val whiteSpaceBitVector: Array[Long] =
    val b = new Array[Long](256 / 64)
    for i <- 0 until 256 do
      import JSONToken.*
      i match
        case WS | WS_T | WS_R | WS_N =>
          b(i / 64) |= (1L << (i % 64))
        case _ =>
    b

  private def utf8CharLen(code: Int): Int =
    val i = code & 0xff
    if (i & 0x80) == 0 then
      // 0xxxxxxx
      0
    else if (i & 0xe0) == 0xc0 then
      // 110xxxxx
      1
    else if (i & 0xf0) == 0xe0 then
      // 1110xxxx
      2
    else if (i & 0xf8) == 0xf0 then
      3
    else
      -1

  private[json] final val HexChars: Array[Int] =
    val arr = Array.fill(128)(-1)
    var i   = 0
    while i < 10 do
      arr(i + '0') = i;
      i += 1
    i = 0
    while i < 16 do
      arr(i + 'a') = 10 + i;
      arr(i + 'A') = 10 + i;
      i += 1
    arr

end JSONScanner

class JSONScanner[J](private val s: JSONSource, private val handler: JSONHandler[J])
    extends LogSupport:
  private var cursor: Int       = 0
  private val sourceLength: Int = s.length

  /**
    * The byte at `index`, or 0 past the end of the input. A truncated input then reaches a check
    * that throws a [[JSONParseException]] instead of reading out of bounds, which Scala.js does not
    * check in optimized builds.
    */
  private inline def byteAt(index: Int): Byte =
    if index < sourceLength then
      s(index)
    else
      0

  private def unexpectedEOF(): Exception =
    new UnexpectedEOF(line, cursor - lineStartPos, cursor, "Unexpected EOF")

  private var depth: Int         = 0
  private var lineStartPos: Int  = 0
  private var line: Int          = 0
  private var lastValueLine: Int = -1
  // Created on first use: most strings have no escapes, so a parse often never needs it
  private var sbBuf: StringBuilder = null
  private def sb: StringBuilder    =
    if sbBuf == null then
      sbBuf = StringBuilder()
    sbBuf

  // Buffer for comments collected during whitespace skipping
  // Created on the first comment (JSONC); plain JSON never needs it
  private var commentBuf: scala.collection.mutable.ArrayBuffer[(JSONComment, Boolean)]    = null
  private def commentBuffer: scala.collection.mutable.ArrayBuffer[(JSONComment, Boolean)] =
    if commentBuf == null then
      commentBuf = scala.collection.mutable.ArrayBuffer[(JSONComment, Boolean)]()
    commentBuf

  import JSONScanner.*
  import JSONToken.*

  private def skipWhiteSpaces: Unit =
    var toContinue = true
    while toContinue && cursor < s.length do
      val ch = byteAt(cursor)
      (ch: @switch) match
        case WS | WS_T | WS_R =>
          cursor += 1
        case WS_N =>
          cursor += 1
          line += 1
          lineStartPos = cursor
        case Slash =>
          if cursor + 1 < s.length then
            val next = byteAt(cursor + 1)
            if next == Slash then
              scanLineComment()
            else if next == '*' then
              scanBlockComment()
            else
              toContinue = false
          else
            toContinue = false
        case _ =>
          toContinue = false

  private def scanLineComment(): Unit =
    val commentLine = line
    val start       = cursor
    cursor += 2 // skip //
    while cursor < s.length && byteAt(cursor) != WS_N do
      cursor += 1
    val text       = s.substring(start, cursor)
    val isTrailing = commentLine == lastValueLine && lastValueLine >= 0
    commentBuffer += ((JSONComment(text), isTrailing))

  private def scanBlockComment(): Unit =
    val commentLine = line
    val start       = cursor
    cursor += 2 // skip /*
    var found = false
    while !found && cursor + 1 < s.length do
      if byteAt(cursor) == '*' && byteAt(cursor + 1) == Slash then
        cursor += 2
        found = true
      else
        if byteAt(cursor) == WS_N then
          line += 1
          lineStartPos = cursor + 1
        cursor += 1
    if !found then
      throw new UnexpectedEOF(line, cursor - lineStartPos, cursor, "Unterminated block comment")
    val text       = s.substring(start, cursor)
    val isTrailing = commentLine == lastValueLine && lastValueLine >= 0
    commentBuffer += ((JSONComment(text), isTrailing))

  private def flushComments(ctx: JSONContext[J]): Unit =
    if commentBuf != null && commentBuf.nonEmpty then
      for (comment, isTrailing) <- commentBuffer do
        ctx.addComment(comment, isTrailing)
      commentBuffer.clear()

  private def unexpected(expected: String): Exception =
    val char = byteAt(cursor)
    new UnexpectedToken(
      line,
      cursor - lineStartPos,
      cursor,
      f"Found '${String.valueOf(char.toChar)}' 0x${char}%02x. expected: ${expected}"
    )

  private def flushHandlerComments(): Unit =
    handler match
      case ctx: JSONContext[J @unchecked] =>
        flushComments(ctx)
      case _ =>
        if commentBuf != null then
          commentBuf.clear()

  private def push(ctx: JSONContext[J], stack: List[JSONContext[J]]): List[JSONContext[J]] =
    depth += 1
    if depth > JSONScanner.MaxDepth then
      throw new TooDeepNesting(line, cursor - 1 - lineStartPos, cursor - 1, JSONScanner.MaxDepth)
    ctx :: stack

  private def close(ctx: JSONContext[J]): Unit =
    depth -= 1
    ctx.closeContext(s, cursor)

  def scan: Unit =
    try
      skipWhiteSpaces
      if cursor >= s.length then
        throw new UnexpectedEOF(line, cursor - lineStartPos, cursor, "Unexpected EOF")
      flushHandlerComments()
      (byteAt(cursor): @switch) match
        case LBracket =>
          cursor += 1
          rscan(OBJECT_START, push(handler.objectContext(s, cursor - 1), Nil))
        case LSquare =>
          cursor += 1
          rscan(ARRAY_START, push(handler.arrayContext(s, cursor - 1), Nil))
        case other =>
          throw unexpected("object or array")
      skipWhiteSpaces
      flushHandlerComments()
    catch
      case e: ArrayIndexOutOfBoundsException =>
        throw new UnexpectedEOF(line, cursor - lineStartPos, cursor, s"Unexpected EOF")

  private final def scanObject(stack: List[JSONContext[J]]): Unit =
    cursor += 1
    rscan(OBJECT_START, push(stack.head.objectContext(s, cursor - 1), stack))

  private final def scanArray(stack: List[JSONContext[J]]): Unit =
    cursor += 1
    rscan(ARRAY_START, push(stack.head.arrayContext(s, cursor - 1), stack))

  private final def scanAny(ctx: JSONContext[J]): J =
    skipWhiteSpaces
    flushComments(ctx)
    if cursor >= s.length then
      throw new UnexpectedEOF(line, cursor - lineStartPos, cursor, "Unexpected EOF")
    (byteAt(cursor): @switch) match
      case DoubleQuote =>
        scanString(ctx)
        markValueLine()
      case LBracket =>
        val objectCtx = ctx.objectContext(s, cursor)
        cursor += 1
        rscan(OBJECT_START, push(objectCtx, Nil))
        ctx.add(objectCtx.result)
        markValueLine()
      case LSquare =>
        val arrayCtx = ctx.arrayContext(s, cursor)
        cursor += 1
        rscan(ARRAY_START, push(arrayCtx, Nil))
        ctx.add(arrayCtx.result)
        markValueLine()
      case '-' | '0' | '1' | '2' | '3' | '4' | '5' | '6' | '7' | '8' | '9' =>
        scanNumber(ctx)
      case 't' =>
        scanTrue(ctx)
      case 'f' =>
        scanFalse(ctx)
      case 'n' =>
        scanNull(ctx)
      case _ =>
        throw unexpected("unknown json token")
    end match
    // Scan trailing comments
    skipWhiteSpaces
    flushComments(ctx)
    ctx.result

  end scanAny

  private def markValueLine(): Unit = lastValueLine = line

  @tailrec
  private final def rscan(state: Int, stack: List[JSONContext[J]]): Unit =
    skipWhiteSpaces
    if cursor >= s.length then
      throw new UnexpectedEOF(line, cursor - lineStartPos, cursor, "Unexpected EOF")
    flushComments(stack.head)
    val ch = byteAt(cursor)
    if state == DATA then
      if ch == LSquare then
        cursor += 1
        rscan(ARRAY_START, push(stack.head.arrayContext(s, cursor - 1), stack))
      else if ch == LBracket then
        cursor += 1
        rscan(OBJECT_START, push(stack.head.objectContext(s, cursor - 1), stack))
      else
        val ctx = stack.head
        if (ch >= '0' && ch <= '9') || ch == '-' then
          scanNumber(ctx)
          rscan(ctx.endScannerState, stack)
        else if ch == DoubleQuote then
          scanString(ctx)
          markValueLine()
          rscan(ctx.endScannerState, stack)
        else if ch == 't' then
          scanTrue(ctx)
          rscan(ctx.endScannerState, stack)
        else if ch == 'f' then
          scanFalse(ctx)
          rscan(ctx.endScannerState, stack)
        else if ch == 'n' then
          scanNull(ctx)
          rscan(ctx.endScannerState, stack)
        // Trailing comma support: closing bracket after comma in DATA state
        else if (ch == RSquare && !stack.head.isObjectContext) ||
          (ch == RBracket && stack.head.isObjectContext)
        then
          val ctx1 = stack.head
          val tail = stack.tail
          close(ctx1)
          cursor += 1
          markValueLine()
          if tail.nonEmpty then
            rscan(tail.head.endScannerState, tail)
        else
          throw unexpected("json value")
        end if
    else if (ch == RSquare && (state == ARRAY_END || state == ARRAY_START)) ||
      (ch == RBracket && (state == OBJECT_END || state == OBJECT_START))
    then
      if stack.isEmpty then
        throw unexpected("obj or array")
      else
        val ctx1 = stack.head
        val tail = stack.tail
        close(ctx1)
        cursor += 1
        markValueLine()
        if tail.isEmpty then {
          // root context
        } else
          val ctx2 = tail.head
          rscan(ctx2.endScannerState, tail)
    else if state == OBJECT_KEY then
      if ch == DoubleQuote then
        scanString(stack.head)
        rscan(SEPARATOR, stack)
      // Trailing comma support: closing bracket after comma in OBJECT_KEY state
      else if ch == RBracket then
        val ctx1 = stack.head
        val tail = stack.tail
        close(ctx1)
        cursor += 1
        markValueLine()
        if tail.nonEmpty then
          rscan(tail.head.endScannerState, tail)
      else
        throw unexpected("DoubleQuote")
    else if state == SEPARATOR then
      if ch == Colon then
        cursor += 1
        rscan(DATA, stack)
      else
        throw unexpected("Colon")
    else if state == ARRAY_END then
      if ch == Comma then
        cursor += 1
        rscan(DATA, stack)
      else
        throw unexpected("RSquare or comma")
    else if state == OBJECT_END then
      if ch == Comma then
        cursor += 1
        rscan(OBJECT_KEY, stack)
      else
        throw unexpected("RBracket or comma")
    else if state == ARRAY_START then
      rscan(DATA, stack)
    else
      rscan(OBJECT_KEY, stack)

    end if

  end rscan

  private def cursorChar: Byte =
    if cursor < s.length then
      byteAt(cursor)
    else
      -1

  private def scanNumber(ctx: JSONContext[J]): Unit =
    val numberStart = cursor

    var ch = byteAt(cursor)
    if ch == Minus then
      cursor += 1
      ch = byteAt(cursor)

    if ch == '0' then
      cursor += 1
      ch = cursorChar
    else if '1' <= ch && ch <= '9' then
      while '0' <= ch && ch <= '9' do
        cursor += 1
        ch = cursorChar
    else
      throw unexpected("digits")

    // frac
    var dotIndex = -1
    if ch == '.' then
      dotIndex = cursor
      cursor += 1
      ch = byteAt(cursor)
      if '0' <= ch && ch <= '9' then
        while '0' <= ch && ch <= '9' do
          cursor += 1
          ch = cursorChar
      else
        throw unexpected("digist")

    // exp
    var expIndex = -1
    if ch == Exp || ch == ExpL then
      expIndex = cursor
      cursor += 1
      ch = byteAt(cursor)
      if ch == Plus | ch == Minus then
        cursor += 1
        ch = byteAt(cursor)
      if '0' <= ch && ch <= '9' then
        while '0' <= ch && ch <= '9' do
          cursor += 1
          ch = cursorChar
      else
        throw unexpected("digits")

    val numberEnd = cursor
    if numberStart < numberEnd then
      ctx.addNumber(s, numberStart, numberEnd, dotIndex, expIndex)
    markValueLine()

  end scanNumber

  private def ensure(length: Int): Unit =
    if cursor + length > s.length then
      throw new UnexpectedEOF(
        line,
        cursor - lineStartPos,
        cursor,
        s"Expected having ${length} characters, but ${s.length - cursor} is left"
      )

  private def scanTrue(ctx: JSONContext[J]): Unit =
    ensure(4)
    if byteAt(cursor) == 't' && byteAt(cursor + 1) == 'r' && byteAt(cursor + 2) == 'u' &&
      byteAt(cursor + 3) == 'e'
    then
      cursor += 4
      ctx.addBoolean(s, true, cursor - 4, cursor)
      markValueLine()
    else
      throw unexpected("true")

  private def scanFalse(ctx: JSONContext[J]): Unit =
    ensure(5)
    if byteAt(cursor) == 'f' && byteAt(cursor + 1) == 'a' && byteAt(cursor + 2) == 'l' &&
      byteAt(cursor + 3) == 's' && byteAt(cursor + 4) == 'e'
    then
      cursor += 5
      ctx.addBoolean(s, false, cursor - 5, cursor)
      markValueLine()
    else
      throw unexpected("false")

  private def scanNull(ctx: JSONContext[J]): Unit =
    ensure(4)
    if byteAt(cursor) == 'n' && byteAt(cursor + 1) == 'u' && byteAt(cursor + 2) == 'l' &&
      byteAt(cursor + 3) == 'l'
    then
      cursor += 4
      ctx.addNull(s, cursor - 4, cursor)
      markValueLine()
    else
      throw unexpected("null")

  private final def scanSimpleString: Int =
    var i  = 0
    var ch = byteAt(cursor + i) & 0xff
    while ch != DoubleQuote do
      if ch < 0x20 then
        // byteAt returns 0 past the end, so the EOF check stays off the per-byte path
        if cursor + i >= sourceLength then
          throw unexpectedEOF()
        throw unexpected("utf8")
      if ch == BackSlash then
        return -1
      i += 1
      ch = byteAt(cursor + i) & 0xff
    i

  private final def scanString(ctx: JSONContext[J]): Unit =
    cursor += 1
    val stringStart = cursor
    val k           = scanSimpleString
    if k != -1 then
      cursor += k + 1
      ctx.addString(s, stringStart, cursor - 1)
      return

    sb.clear()
    var continue = true
    while continue do
      if cursor >= sourceLength then
        throw unexpectedEOF()
      val ch = byteAt(cursor)
      (ch: @switch) match
        case DoubleQuote =>
          cursor += 1
          continue = false
        case BackSlash =>
          scanEscape(sb)
        case _ =>
          scanUtf8(sb)
    ctx.addUnescapedString(sb.result())

//  def scanUtf8_slow: Unit = {
//    // utf-8: 0020 ... 10ffff
//    val ch = s(cursor)
//    val b1 = ch & 0xFF
//    if ((b1 & 0x80) == 0 && ch >= 0x20) {
//      // 0xxxxxxx
//      cursor += 1
//    } else if ((b1 & 0xE0) == 0xC0) {
//      // 110xxxxx
//      cursor += 1
//      scanUtf8Body(1)
//    } else if ((b1 & 0xF0) == 0xE0) {
//      // 1110xxxx
//      cursor += 1
//      scanUtf8Body(2)
//    } else if ((b1 & 0xF8) == 0xF0) {
//      // 11110xxx
//      cursor += 1
//      scanUtf8Body(3)
//    } else {
//      throw unexpected("utf8")
//    }
//  }

  private def scanUtf8(sb: StringBuilder): Unit =
    val ch                = byteAt(cursor)
    val first5bit         = (ch & 0xf8) >> 3
    val isValidUtf8Header = validUtf8BitVector & (1L << first5bit)
    if isValidUtf8Header != 0L then
      val pos     = (ch & 0xf0) >> (4 - 1)
      val mask    = 0x03L << pos
      val utf8len = (utf8CharLenTable & mask) >> pos
      val start   = cursor
      cursor += 1
      scanUtf8Body(utf8len.toInt)
      sb.append(s.substring(start, cursor))
    else
      throw unexpected("utf8")

  @tailrec
  private def scanUtf8Body(n: Int): Unit =
    if n > 0 then
      val ch = byteAt(cursor)
      val b  = ch & 0xff
      if (b & 0xc0) == 0x80 then
        // 10xxxxxx
        cursor += 1
        scanUtf8Body(n - 1)
      else
        throw unexpected("utf8 body")

  private def scanEscape(sb: StringBuilder): Unit =
    cursor += 1
    val ch = byteAt(cursor)
    (ch: @switch) match
      case DoubleQuote =>
        sb.append('"')
        cursor += 1
      case BackSlash =>
        sb.append('\\')
        cursor += 1
      case Slash =>
        sb.append('/')
        cursor += 1
      case 'b' =>
        sb.append('\b')
        cursor += 1
      case 'f' =>
        sb.append('\f')
        cursor += 1
      case 'n' =>
        sb.append('\n')
        cursor += 1
      case 'r' =>
        sb.append('\r')
        cursor += 1
      case 't' =>
        sb.append('\t')
        cursor += 1
      case 'u' =>
        cursor += 1
        val hexCode = scanHex(4, 0).toChar
        sb.append(hexCode)
      case _ =>
        throw unexpected("escape")

    end match

  end scanEscape

  @tailrec
  private def scanHex(n: Int, code: Int): Int =
    if n == 0 then
      code
    else
      val ch = byteAt(cursor)
      if (ch >= 'a' && ch <= 'f') ||
        (ch >= 'A' && ch <= 'F') ||
        (ch >= '0' && ch <= '9')
      then
        // OK
        cursor += 1
        scanHex(n - 1, (code << 4) | HexChars(ch))
      else
        throw unexpected("hex")

end JSONScanner
