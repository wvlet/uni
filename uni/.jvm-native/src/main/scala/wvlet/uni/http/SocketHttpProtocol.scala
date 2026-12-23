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
package wvlet.uni.http

import java.nio.charset.StandardCharsets

/**
  * Result of reading one request from a keep-alive connection.
  */
private[http] enum ReadResult:
  /** A request; `keepAlive` tells whether the connection may serve another one after it. */
  case Req(request: Request, keepAlive: Boolean)

  /** A request the server must reject with `status`, then close the connection. */
  case Error(status: HttpStatus, message: String)
  case Closed

/**
  * Size limits of one request, as Netty's `HttpServerCodec` and `HttpObjectAggregator` set them.
  *
  * @param maxInitialLineLength
  *   the request line (414 when exceeded), and the size line of a chunk (400)
  * @param maxHeaderSize
  *   the header block after the request line, and the trailers of a chunked body (431)
  * @param maxContentLength
  *   the body as sent, or after chunked decoding (413)
  * @param maxStreamingRequestSize
  *   the body of a request the handler reads as a stream, as sent or after chunked decoding (413)
  */
private[http] case class HttpReaderLimits(
    maxInitialLineLength: Int = HttpReaderLimits.DefaultMaxInitialLineLength,
    maxHeaderSize: Int = HttpReaderLimits.DefaultMaxHeaderSize,
    maxContentLength: Int = 1024 * 1024,
    maxStreamingRequestSize: Long = HttpReaderLimits.DefaultMaxStreamingRequestSize
)

private[http] object HttpReaderLimits:
  final val DefaultMaxInitialLineLength    = 4096
  final val DefaultMaxHeaderSize           = 8192
  final val DefaultMaxStreamingRequestSize = 1L << 30

/**
  * An HTTP/1.1 request reader over a connection. Handles keep-alive (multiple requests per
  * connection) by retaining any bytes read past the current request. Bodies are framed by
  * `Content-Length` or `Transfer-Encoding: chunked`.
  *
  * The reader is strict where a lenient parser would let a front proxy and this server disagree on
  * where a request ends (request smuggling): a bare CR or LF, obs-fold, a header name that is not a
  * token, whitespace before the colon, control characters in values, a non-numeric or repeated
  * `Content-Length`, and a `Transfer-Encoding` whose final coding is not `chunked` are all
  * rejected. `spec/lean/UniSpec/HttpReader.lean` models these rules.
  *
  * Bytes go straight from the socket into one growable `Array[Byte]`, and the request is parsed
  * from it in place, so a request costs no per-byte boxing or line splitting.
  *
  * @param read
  *   reads bytes from the socket into `(buf, off, len)`; returns the number read, 0 on timeout, or
  *   less than 0 on EOF. The `idle` argument is true when waiting for the first bytes of a new
  *   request (nothing is buffered) and false once a request has started arriving, so the caller can
  *   apply an idle timeout vs a request deadline.
  * @param sendContinue
  *   writes `100 Continue` for a request with `Expect: 100-continue`, before its body is read.
  *   Returns false when the connection is gone.
  */
private[http] class HttpConnectionReader(
    read: HttpConnectionReader.Read,
    limits: HttpReaderLimits,
    sendContinue: () => Boolean = () => true
):
  import HttpConnectionReader.*

  private var buf = new Array[Byte](InitialBufferSize)
  // Unconsumed bytes are buf[start, end). While a request is read, positions are relative to start,
  // because fill() may move the bytes.
  private var start = 0
  private var end   = 0

  private def buffered: Int = end - start

  // Whether a streamed body is being read, so an empty buffer doesn't mean "waiting for a request"
  private var bodyActive = false
  // The streamed body of the current request, until the server finishes it
  private var body: BodyStream = null

  private var lastHttp10 = false

  /** Whether the last request came from an HTTP/1.0 client, which can't read a chunked response. */
  def isHttp10: Boolean = lastHttp10

  /** The read buffer's current size, for tests. */
  private[http] def bufferCapacity: Int = buf.length

  // The byte at a position relative to start
  private inline def at(rel: Int): Int = buf(start + rel) & 0xff

  /**
    * Read more bytes into the buffer, compacting or growing it first if full. Returns the bytes
    * read: 0 on timeout, less than 0 on EOF.
    */
  private def fill(): Int =
    if end == buf.length then
      if start > 0 then
        System.arraycopy(buf, start, buf, 0, buffered)
        end -= start
        start = 0
      if end == buf.length then
        buf = java.util.Arrays.copyOf(buf, buf.length * 2)
    val n = read.read(buf, end, buf.length - end, buffered == 0 && !bodyActive)
    if n > 0 then
      end += n
    n

  /** Make the byte at `rel` available. Returns > 0 when it is, 0 on timeout, < 0 on EOF. */
  private def ensure(rel: Int): Int =
    var n = 1
    while n > 0 && buffered <= rel do
      n = fill()
    n

  /**
    * Skip the empty lines (CRLF, or a bare LF) at the front of the buffer. RFC 9112 Section 2.2
    * lets a server ignore them before a request line; a CR without its LF is not one, so it stays
    * for the request-line scan to reject. A CR that is the last byte buffered stays too: whether
    * its LF follows is not known yet.
    */
  private def skipEmptyLines(): Unit =
    var skipping = true
    while skipping && buffered > 0 do
      if buf(start) == '\n' then
        start += 1
      else if buf(start) == '\r' && buffered > 1 && buf(start + 1) == '\n' then
        start += 2
      else
        skipping = false

  /**
    * Between requests: drop the empty lines left before the next request line (which
    * [[readRequest]] skips anyway), and return whether no bytes remain buffered, so the connection
    * can wait for its next request elsewhere. A buffer grown for a large request shrinks back, so
    * an idle connection holds only a small one.
    */
  def drainLineBreaks(): Boolean =
    skipEmptyLines()
    if buffered == 0 then
      start = 0
      end = 0
      if buf.length > InitialBufferSize then
        buf = new Array[Byte](InitialBufferSize)
      true
    else
      false

  /**
    * Between requests, with nothing buffered: read the bytes already waiting with `readNow`, which
    * must not wait (it returns > 0 bytes, 0 when none are waiting, < 0 on EOF). Returns its result.
    * A connection with nothing waiting can then wait for its next request elsewhere, without a
    * separate readiness check.
    */
  def readWaiting(readNow: HttpConnectionReader.ReadNow): Int =
    val n = readNow.read(buf, end, buf.length - end)
    if n > 0 then
      end += n
    n

  private def onlyWhitespaceBuffered: Boolean =
    var i = start
    while i < end && isHttpWhitespace(buf(i) & 0xff) do
      i += 1
    i == end

  // ISO-8859-1 maps each byte to the char with the same code. The hibyte constructor fills the
  // string directly; Scala Native decodes the Charset form through a CharsetDecoder and CharBuffer.
  @annotation.nowarn("cat=deprecation")
  private def latin1(from: Int, until: Int): String = String(buf, 0, start + from, until - from)

  /** Whether the bytes at [from, until) are exactly `s` (ASCII) */
  private def bytesEqual(from: Int, until: Int, s: String): Boolean =
    if until - from != s.length then
      false
    else
      var i = 0
      while i < s.length && at(from + i) == s.charAt(i) do
        i += 1
      i == s.length

  /**
    * A header name: the shared string for a common spelling (`Host`, `content-type`, ...), so the
    * usual headers allocate no name, or a new string otherwise. Only an exact match is reused, so
    * the original spelling is kept.
    */
  private def headerName(from: Int, until: Int): String =
    val len = until - from
    if len < KnownNames.length then
      val candidates = KnownNames(len)
      var i          = 0
      while i < candidates.length do
        if bytesEqual(from, until, candidates(i)) then
          return candidates(i)
        i += 1
    latin1(from, until)

  /** The method named by bytes [0, end), case-sensitively (RFC 9110 §9.1), or null */
  private def methodAt(end: Int): HttpMethod =
    var i = 0
    while i < Methods.length do
      if bytesEqual(0, end, Methods(i).name) then
        return Methods(i)
      i += 1
    null

  private def bad(message: String): ReadResult = ReadResult.Error(
    HttpStatus.BadRequest_400,
    message
  )

  /** The result of a read that ended before the request did. */
  private def cutShort(n: Int, message: String): ReadResult =
    if n == 0 then
      ReadResult.Error(HttpStatus.RequestTimeout_408, "Request timeout")
    else
      bad(message)

  /**
    * Validate one header (or trailer) line at [from, until) and return the 400 message, or null.
    * The name and trimmed value are stored in `nameEnd`/`valueStart`/`valueEnd`.
    */
  private var nameEnd    = 0
  private var valueStart = 0
  private var valueEnd   = 0

  private def checkHeaderLine(from: Int, until: Int): String =
    val first = at(from)
    if first == ' ' || first == '\t' then
      return "Obsolete line folding"
    var colon = from
    while colon < until && at(colon) != ':' do
      colon += 1
    if colon == until then
      return "Invalid header line"
    if colon == from then
      return "Invalid header name"
    var i = from
    while i < colon do
      if !isTokenChar(at(i)) then
        return "Invalid header name"
      i += 1
    var vs = colon + 1
    var ve = until
    while vs < ve && isBlank(at(vs)) do
      vs += 1
    while ve > vs && isBlank(at(ve - 1)) do
      ve -= 1
    i = vs
    while i < ve do
      if isInvalidValueChar(at(i)) then
        return "Invalid header value"
      i += 1
    nameEnd = colon
    valueStart = vs
    valueEnd = ve
    null

  end checkHeaderLine

  /**
    * Scan lines from `from` until an empty line, checking line endings, the size limit, and each
    * line as a header, which is added to `headers` unless it is null (trailers are dropped).
    * Returns the position after the empty line's LF, or -1 with the error in `scanError`.
    */
  private var scanError: ReadResult = null

  private def scanLines(
      from: Int,
      maxSize: Int,
      tooLarge: ReadResult,
      onEof: String,
      headers: HttpMultiMap.Builder
  ): Int =
    var i         = from
    var lineStart = from
    // Whether the previous byte was a CR. The byte before `from` is the LF that ended a line.
    var cr = false
    while true do
      if i >= buffered then
        val n = fill()
        if n <= 0 then
          scanError = cutShort(n, onEof)
          return -1
      else
        val b = at(i)
        if b == '\n' then
          if !cr then
            scanError = bad("Invalid line ending")
            return -1
          val lineEnd = i - 1
          if lineEnd == lineStart then
            return i + 1
          val err = checkHeaderLine(lineStart, lineEnd)
          if err != null then
            scanError = bad(err)
            return -1
          if headers != null then
            headers.add(headerName(lineStart, nameEnd), latin1(valueStart, valueEnd))
          lineStart = i + 1
          cr = false
        else if cr then
          scanError = bad("Invalid line ending")
          return -1
        else if b == '\r' then
          cr = true
        else if i - from >= maxSize then
          scanError = tooLarge
          return -1
        i += 1
    end while
    -1

  end scanLines

  /**
    * Read the next request. When `streaming` accepts its head, the request's content is a
    * [[BodyStream]] over the rest of the body rather than the bytes; the caller must then call
    * [[finishBody]] once the response is decided, before reading the next request.
    */
  def readRequest(streaming: Request => Boolean = null): ReadResult =
    // Skip the empty lines before the request line (RFC 9112 §2.2). A bare CR there is no empty
    // line: the scan below rejects it
    var skipping = true
    while skipping do
      skipEmptyLines()
      if buffered == 0 then
        start = 0
        end = 0
        if fill() <= 0 then
          return ReadResult.Closed
      else if buffered == 1 && buf(start) == '\r' then
        // A CR whose next byte has not arrived yet. Ending there closes quietly, as after an
        // empty line
        if fill() <= 0 then
          return ReadResult.Closed
      else
        skipping = false

    // The request line: scan to its LF, checking line endings and its length
    var i       = 0
    var lineEnd = -1
    var cr      = false
    while lineEnd < 0 do
      if i >= buffered then
        val n = fill()
        if n <= 0 then
          return if n < 0 && onlyWhitespaceBuffered then
            ReadResult.Closed
          else
            cutShort(n, "Incomplete request")
      else
        val b = at(i)
        if b == '\n' then
          if !cr then
            return bad("Invalid line ending")
          lineEnd = i - 1
        else if cr then
          return bad("Invalid line ending")
        else if b == '\r' then
          cr = true
        else if i >= limits.maxInitialLineLength then
          return ReadResult.Error(HttpStatus.UriTooLong_414, "Request line too long")
        i += 1

    // METHOD SP target SP HTTP/1.x, with exactly one SP between the words (RFC 9112 Section 3)
    var sp = 0
    while sp < lineEnd && at(sp) != ' ' do
      sp += 1
    if sp == 0 || sp == lineEnd then
      return bad("Malformed request line")
    val targetStart = sp + 1
    var targetEnd   = targetStart
    while targetEnd < lineEnd && at(targetEnd) != ' ' do
      targetEnd += 1
    if targetEnd == targetStart || targetEnd == lineEnd then
      return bad("Malformed request line")
    val versionStart = targetEnd + 1
    if versionStart == lineEnd then
      return bad("Malformed request line")
    var k = versionStart
    while k < lineEnd do
      if at(k) == ' ' then
        return bad("Malformed request line")
      k += 1
    val http10 =
      if lineEnd - versionStart == 8 && at(versionStart) == 'H' && at(versionStart + 1) == 'T' &&
        at(versionStart + 2) == 'T' && at(versionStart + 3) == 'P' && at(versionStart + 4) == '/' &&
        isDigit(at(versionStart + 5)) && at(versionStart + 6) == '.' &&
        isDigit(at(versionStart + 7))
      then
        val major = at(versionStart + 5)
        val minor = at(versionStart + 7)
        if major == '1' && minor == '1' then
          false
        else if major == '1' && minor == '0' then
          true
        else
          return ReadResult.Error(
            HttpStatus.HttpVersionNotSupported_505,
            "HTTP version not supported"
          )
      else
        return bad("Invalid HTTP version")
    lastHttp10 = http10
    k = 0
    while k < sp do
      if !isTokenChar(at(k)) then
        return bad("Invalid method")
      k += 1
    k = targetStart
    while k < targetEnd do
      if isControl(at(k)) then
        return bad("Invalid request target")
      k += 1
    val target = latin1(targetStart, targetEnd)

    // Headers, up to the empty line
    val headerBuilder = HttpMultiMap.newBuilder
    val headStart     = lineEnd + 2
    val headEnd       = scanLines(
      headStart,
      limits.maxHeaderSize,
      HeaderTooLarge,
      "Incomplete request",
      headerBuilder
    )
    if headEnd < 0 then
      return scanError
    var headers = headerBuilder.result()

    if headers.getAll(HttpHeader.Host).sizeIs > 1 then
      return bad("Multiple Host headers")

    // Framing (RFC 9112 §6). A request with both Transfer-Encoding and Content-Length may be an
    // attempt to smuggle a request past a proxy that reads the other one: decode it by
    // Transfer-Encoding, as the RFC says, and close the connection after the response.
    val transferEncodings = headers.getAll(HttpHeader.TransferEncoding)
    val contentLengths    = headers.getAll(HttpHeader.ContentLength)
    val chunked           = transferEncodings.nonEmpty
    var declaredLength    = 0L
    if chunked then
      if http10 then
        return bad("Transfer-Encoding is not allowed in HTTP/1.0")
      val codings = tokens(transferEncodings)
      if codings.last != "chunked" then
        return bad("Invalid Transfer-Encoding")
      // `chunked` must not be applied more than once (RFC 9112 Section 7.1)
      if codings.init.contains("chunked") then
        return bad("Invalid Transfer-Encoding")
      if codings.sizeIs > 1 then
        return ReadResult.Error(HttpStatus.NotImplemented_501, "Unsupported Transfer-Encoding")
    else if contentLengths.nonEmpty then
      if contentLengths.sizeIs > 1 || contentLengths.head.contains(',') then
        return bad("Multiple Content-Length values")
      val v = contentLengths.head
      if v.isEmpty || !v.forall(c => c >= '0' && c <= '9') then
        return bad("Invalid Content-Length")
      // A value that doesn't fit in a Long is not a length, as in Netty: 400, not 413
      v.toLongOption match
        case None =>
          return bad("Invalid Content-Length")
        case Some(n) =>
          declaredLength = n

    // Whether the handler reads the body as a stream, decided on the head before any body bytes.
    // Only a request with a body and a known method is offered; others are read as before.
    val streamed =
      streaming != null &&
        (chunked || declaredLength > 0) && {
          val m = methodAt(sp)
          m != null && streaming(Request(m, Request.decodeRequestTarget(target), headers))
        }
    val maxBody =
      if streamed then
        limits.maxStreamingRequestSize
      else
        limits.maxContentLength.toLong
    if declaredLength > maxBody then
      return ReadResult.Error(HttpStatus.PayloadTooLarge_413, "Request body too large")
    val contentLength = declaredLength.toInt

    // Method names are case-sensitive (RFC 9110 §9.1); uni-netty answers an unknown one with 501.
    // Checked after the framing headers, so a request with broken ones gets 400, as in uni-netty.
    val method = methodAt(sp)
    if method == null then
      return ReadResult.Error(
        HttpStatus.NotImplemented_501,
        s"Unsupported HTTP method: ${latin1(0, sp)}"
      )

    // Expect (RFC 9110 §10.1.1); HTTP/1.0 doesn't define it, so it is ignored there, as in Netty
    var expectContinue = false
    val expects        = headers.getAll(HttpHeader.Expect)
    if expects.nonEmpty && !http10 then
      if expects.sizeIs == 1 && expects.head.equalsIgnoreCase("100-continue") then
        expectContinue = true
        headers = headers.remove(HttpHeader.Expect)
      else
        return ReadResult.Error(HttpStatus.ExpectationFailed_417, "Unsupported expectation")

    // The client waits for 100 Continue before it sends the body. Skip it when the body has started
    // arriving anyway. A streamed body sends it on its first read, so a filter can still refuse it.
    if !streamed && expectContinue && buffered == headEnd && (chunked || contentLength > 0) then
      if !sendContinue() then
        return ReadResult.Closed

    val connectionTokens = tokens(headers.getAll(HttpHeader.Connection))
    val keepAlive        =
      !connectionTokens.contains("close") &&
        (!http10 || connectionTokens.contains("keep-alive")) &&
        !(chunked && contentLengths.nonEmpty)

    if streamed then
      val stream = BodyStream(chunked, declaredLength, expectContinue && buffered == headEnd)
      // The body starts at the front of the buffer; the stream consumes it from there
      start += headEnd
      if start == end then
        start = 0
        end = 0
      body = stream
      bodyActive = true
      if chunked then
        // Framed by chunks, so a Content-Length sent alongside doesn't describe the body
        headers = headers.remove(HttpHeader.TransferEncoding).remove(HttpHeader.ContentLength)
      val length =
        if chunked then
          -1L
        else
          declaredLength
      val request = Request(
        method = method,
        uri = Request.decodeRequestTarget(target),
        headers = headers,
        content = HttpContent.stream(stream, length, Some(HttpContent.contentTypeOf(headers)))
      )
      return ReadResult.Req(request, keepAlive)

    val (bodyBytes, bodyEnd) =
      if chunked then
        readChunked(headEnd) match
          case Left(error) =>
            return error
          case Right(result) =>
            result
      else
        val n = ensure(headEnd + contentLength - 1)
        if contentLength > 0 && n <= 0 then
          return cutShort(n, "Incomplete request body")
        val b =
          if contentLength == 0 then
            Array.emptyByteArray
          else
            java.util.Arrays.copyOfRange(buf, start + headEnd, start + headEnd + contentLength)
        (b, headEnd + contentLength)

    if chunked then
      // As Netty's aggregator does, the handler sees the decoded length rather than the framing
      headers = headers
        .remove(HttpHeader.TransferEncoding)
        .set(HttpHeader.ContentLength, bodyBytes.length.toString)

    // Consume the request, retaining any leftover for the next (pipelined/keep-alive) request.
    start += bodyEnd
    if start == end then
      start = 0
      end = 0

    val request = Request(
      method = method,
      uri = Request.decodeRequestTarget(target),
      headers = headers,
      content = HttpContent.fromBytes(bodyBytes, headers)
    )
    ReadResult.Req(request, keepAlive)

  end readRequest

  /**
    * Parse a chunk-size line at `from`: the size, with the position after its CRLF in
    * `chunkDataStart`, or -1 with the error in `scanError`. Extensions are skipped.
    */
  private var chunkDataStart = 0

  private def failChunk(error: ReadResult): Long =
    scanError = error
    -1L

  private def chunkSizeLine(from: Int): Long =
    // chunk-size [; chunk-ext] CRLF
    var p         = from
    val lineStart = p
    var size      = 0L
    var digits    = 0
    var b         = 0
    var reading   = true
    while reading do
      val n = ensure(p)
      if n <= 0 then
        return failChunk(cutShort(n, "Incomplete request body"))
      b = at(p)
      val v = hexValue(b)
      if v < 0 then
        reading = false
      else
        // Cap just past Int.MaxValue, so a huge size can't overflow
        size = math.min(size * 16 + v, Int.MaxValue.toLong + 1)
        digits += 1
        // Leading zeros keep the size at 0, so bound the digits too
        if p - lineStart >= limits.maxInitialLineLength then
          return failChunk(bad("Chunk size line too long"))
        p += 1
    // A size that doesn't fit in an Int is not a size, as in Netty: 400, not 413
    if digits == 0 || size > Int.MaxValue then
      return failChunk(bad("Invalid chunk size"))
    if b == ';' then
      // chunk-ext: anything but control characters, up to the CR
      p += 1
      var ext = true
      while ext do
        val n = ensure(p)
        if n <= 0 then
          return failChunk(cutShort(n, "Incomplete request body"))
        b = at(p)
        if b == '\r' || b == '\n' then
          ext = false
        else if isInvalidValueChar(b) then
          return failChunk(bad("Invalid chunk extension"))
        else if p - lineStart >= limits.maxInitialLineLength then
          return failChunk(bad("Chunk size line too long"))
        else
          p += 1
    val n = ensure(p + 1)
    if n <= 0 then
      return failChunk(cutShort(n, "Incomplete request body"))
    if at(p) != '\r' || at(p + 1) != '\n' then
      return failChunk(bad("Invalid chunk size"))
    chunkDataStart = p + 2
    size

  end chunkSizeLine

  /**
    * Decode a chunked body starting at `from`: its bytes and the position after its last trailer
    * line, or the error. Chunk extensions are skipped and trailers dropped, as Netty's aggregator
    * does with them for uni-netty's handlers.
    */
  private def readChunked(from: Int): Either[ReadResult, (Array[Byte], Int)] =
    var out   = new Array[Byte](math.min(InitialBufferSize, limits.maxContentLength))
    var total = 0
    var p     = from
    while true do
      val size = chunkSizeLine(p)
      if size < 0 then
        return Left(scanError)
      // Only a well-formed size line gets 413, so a malformed one gets 400 whatever its size
      if size > limits.maxContentLength - total then
        return Left(ReadResult.Error(HttpStatus.PayloadTooLarge_413, "Request body too large"))
      p = chunkDataStart
      if size == 0 then
        // Trailers, up to the empty line; they are checked like headers, then dropped
        val trailerEnd = scanLines(
          p,
          limits.maxHeaderSize,
          TrailersTooLarge,
          "Incomplete request body",
          null
        )
        if trailerEnd < 0 then
          return Left(scanError)
        return Right((java.util.Arrays.copyOf(out, total), trailerEnd))
      val len = size.toInt
      // chunk-data CRLF
      val m = ensure(p + len + 1)
      if m <= 0 then
        return Left(cutShort(m, "Incomplete request body"))
      if at(p + len) != '\r' || at(p + len + 1) != '\n' then
        return Left(bad("Invalid chunk data"))
      if total + len > out.length then
        out = java.util.Arrays.copyOf(out, math.max(out.length * 2, total + len))
      System.arraycopy(buf, start + p, out, total, len)
      total += len
      p += len + 2
    end while
    Left(bad("Unreachable"))

  end readChunked

  /**
    * A streamed request body, read from this reader's buffer and socket with the same framing as a
    * buffered one. It may be read from any thread until [[finishBody]]; reads are serialized, and
    * the worker never touches the reader while the handler runs.
    *
    * A framing error, a size over `maxStreamingRequestSize`, or a timeout makes every read throw
    * `IOException`, and is kept in [[failure]] so the server answers it instead of the handler's
    * response.
    */
  private[http] final class BodyStream(
      chunked: Boolean,
      length: Long,
      private var continuePending: Boolean
  ) extends java.io.InputStream:
    // Content-Length: bytes left in the body. Chunked: bytes left in the current chunk
    private var remaining =
      if chunked then
        0L
      else
        length

    private var total = 0L
    // A chunk's data was read, so its CRLF comes next
    private var chunkEnd = false
    private var done     = !chunked && length == 0
    private var finished = false
    @volatile
    private var error: ReadResult.Error = null

    /** The error that broke the body off, if any. */
    def failure: Option[ReadResult.Error] = Option(error)

    /** Whether the client is still waiting for `100 Continue`, so it never sent the body. */
    private[HttpConnectionReader] def awaitingContinue: Boolean = continuePending

    private[HttpConnectionReader] def isDone: Boolean = done

    // Whether more than `n` bytes of a Content-Length body are known to remain
    private[HttpConnectionReader] def remainsMoreThan(n: Long): Boolean = !chunked && remaining > n

    private val one = new Array[Byte](1)

    override def read(): Int = synchronized {
      if read(one, 0, 1) < 0 then
        -1
      else
        one(0) & 0xff
    }

    override def read(b: Array[Byte], off: Int, len: Int): Int = synchronized {
      if finished then
        throw java.io.IOException("The request body can't be read after the response is sent")
      readBody(b, off, len)
    }

    /** Read on without the `finished` check, for the server's drain after the response. */
    private[HttpConnectionReader] def readBody(b: Array[Byte], off: Int, len: Int): Int =
      if error != null then
        throw HttpContent.RequestBodyException(error.status, error.message)
      if len == 0 then
        return 0
      if done then
        return -1
      if continuePending then
        continuePending = false
        if !sendContinue() then
          return fail(bad("Connection closed"))
      if chunked && remaining == 0 then
        if !nextChunk() then
          return -1
      if buffered == 0 then
        start = 0
        end = 0
        val n = fill()
        if n <= 0 then
          return fail(cutShort(n, "Incomplete request body"))
      val k = math.min(math.min(len.toLong, buffered.toLong), remaining).toInt
      System.arraycopy(buf, start, b, off, k)
      start += k
      remaining -= k
      if chunked then
        chunkEnd = remaining == 0
      else if remaining == 0 then
        done = true
      k

    // Move to the next chunk's data. Returns false at the end of the body (after the trailers).
    private def nextChunk(): Boolean =
      if chunkEnd then
        val n = ensure(1)
        if n <= 0 then
          fail(cutShort(n, "Incomplete request body"))
        if at(0) != '\r' || at(1) != '\n' then
          fail(bad("Invalid chunk data"))
        start += 2
        chunkEnd = false
      val size = chunkSizeLine(0)
      if size < 0 then
        fail(scanError.asInstanceOf[ReadResult.Error])
      if size > limits.maxStreamingRequestSize - total then
        fail(ReadResult.Error(HttpStatus.PayloadTooLarge_413, "Request body too large"))
      start += chunkDataStart
      if size == 0 then
        val trailerEnd = scanLines(
          0,
          limits.maxHeaderSize,
          TrailersTooLarge,
          "Incomplete request body",
          null
        )
        if trailerEnd < 0 then
          fail(scanError.asInstanceOf[ReadResult.Error])
        start += trailerEnd
        done = true
        false
      else
        remaining = size
        total += size
        true

    end nextChunk

    private def fail(e: ReadResult): Nothing =
      error =
        e match
          case err: ReadResult.Error =>
            err
          case _ =>
            ReadResult.Error(HttpStatus.BadRequest_400, "Incomplete request body")
      throw HttpContent.RequestBodyException(error.status, error.message)

    private[HttpConnectionReader] def finish(): Unit = synchronized {
      finished = true
    }

  end BodyStream

  /**
    * End the current request's streamed body once its response is decided: no more reads, then read
    * and drop what is left, up to `maxDrain` bytes, so the connection can serve its next request.
    * Returns whether it can: false when the body broke off, was longer, or never came (the client
    * still waits for `100 Continue`).
    */
  def finishBody(maxDrain: Int = DrainLimit): BodyEnd =
    val stream = body
    body = null
    if stream == null then
      BodyEnd(reusable = true, failure = None)
    else
      stream.finish()
      // Only an error the handler's reads ran into replaces its response; one met while draining
      // just means the connection can't be reused
      val failure  = stream.failure
      val reusable =
        if failure.nonEmpty || stream.awaitingContinue || stream.remainsMoreThan(maxDrain) then
          false
        else
          val scratch = new Array[Byte](8192)
          var drained = 0L
          try
            while !stream.isDone && drained < maxDrain do
              val n = stream.readBody(
                scratch,
                0,
                math.min(scratch.length.toLong, maxDrain - drained).toInt
              )
              if n > 0 then
                drained += n
            stream.isDone
          catch
            case _: java.io.IOException =>
              false
      bodyActive = false
      if start == end then
        start = 0
        end = 0
      BodyEnd(reusable, failure)
    end if

  end finishBody

end HttpConnectionReader

private[http] object HttpConnectionReader:

  /**
    * How a streamed body ended: whether the connection can serve another request, and the error
    * that broke the body off, which the server answers instead of the handler's response.
    */
  case class BodyEnd(reusable: Boolean, failure: Option[ReadResult.Error])

  /** How much of a streamed body the server reads past the handler to keep the connection. */
  final val DrainLimit = 64 * 1024

  /**
    * Reads socket bytes into `(buf, off, len)`: the number read, 0 on timeout, or less than 0 at
    * EOF. `idle` is true while waiting for the first bytes of a new request. A trait rather than a
    * function, so no call boxes its `Int` arguments or result.
    */
  trait Read:
    def read(buf: Array[Byte], off: Int, len: Int, idle: Boolean): Int

  /** Reads the bytes already waiting without waiting: > 0 bytes, 0 when none, < 0 at EOF. */
  trait ReadNow:
    def read(buf: Array[Byte], off: Int, len: Int): Int

  private val Methods: Array[HttpMethod] = HttpMethod.values

  // Common header names in their canonical and lower-case spellings, by length
  private val KnownNames: Array[Array[String]] =
    val names =
      Seq(
        HttpHeader.Host,
        HttpHeader.UserAgent,
        HttpHeader.Accept,
        HttpHeader.AcceptEncoding,
        HttpHeader.AcceptLanguage,
        HttpHeader.Connection,
        HttpHeader.ContentType,
        HttpHeader.ContentLength,
        HttpHeader.ContentEncoding,
        HttpHeader.TransferEncoding,
        HttpHeader.Authorization,
        HttpHeader.CacheControl,
        HttpHeader.Cookie,
        HttpHeader.Origin,
        HttpHeader.Referer,
        HttpHeader.Upgrade,
        HttpHeader.Expect,
        HttpHeader.Pragma,
        HttpHeader.IfNoneMatch,
        HttpHeader.IfModifiedSince,
        HttpHeader.XForwardedFor
      ).flatMap(n => Seq(n, HttpMultiMap.lowerAscii(n))).distinct
    val maxLen = names.map(_.length).max
    Array.tabulate(maxLen + 1)(len => names.filter(_.length == len).toArray)

  private final val InitialBufferSize = 8192

  private val HeaderTooLarge = ReadResult.Error(
    HttpStatus.HeaderFieldsTooLarge_431,
    "Request header too large"
  )

  private val TrailersTooLarge = ReadResult.Error(
    HttpStatus.HeaderFieldsTooLarge_431,
    "Request trailers too large"
  )

  private inline def isHttpWhitespace(b: Int): Boolean =
    b == '\r' || b == '\n' || b == ' ' || b == '\t'

  private inline def isBlank(b: Int): Boolean = b == ' ' || b == '\t'

  private inline def isDigit(b: Int): Boolean = b >= '0' && b <= '9'

  private inline def isControl(b: Int): Boolean = b < 0x20 || b == 0x7f

  /** Control characters other than HTAB are not allowed in a field value (RFC 9110 §5.5). */
  private inline def isInvalidValueChar(b: Int): Boolean = (b < 0x20 && b != '\t') || b == 0x7f

  // tchar (RFC 9110 §5.6.2)
  private val tokenChars: Array[Boolean] =
    val a = new Array[Boolean](256)
    for c <- ('0' to '9') ++ ('a' to 'z') ++ ('A' to 'Z') ++ "!#$%&'*+-.^_`|~" do
      a(c) = true
    a

  private inline def isTokenChar(b: Int): Boolean = tokenChars(b)

  private def hexValue(b: Int): Int =
    if b >= '0' && b <= '9' then
      b - '0'
    else if b >= 'a' && b <= 'f' then
      b - 'a' + 10
    else if b >= 'A' && b <= 'F' then
      b - 'A' + 10
    else
      -1

  /**
    * The comma-separated list elements of header values, trimmed and ASCII-lower-cased (the default
    * locale could change `I`, and Scala Native has no `Locale.ROOT`).
    */
  private[http] def tokens(values: Seq[String]): Seq[String] = values.flatMap(
    _.split(",", -1).iterator.map(t => HttpMultiMap.lowerAscii(t.trim))
  )

end HttpConnectionReader

/**
  * Serializes a [[Response]] to HTTP/1.1 wire bytes.
  */
private[http] object HttpResponseWriter:

  /**
    * @param includeBody
    *   false for responses to HEAD requests — headers (incl. Content-Length) are written but the
    *   body bytes are omitted, per RFC 9110.
    */
  def serialize(response: Response, keepAlive: Boolean, includeBody: Boolean): Array[Byte] =
    val body = response.content.toContentBytes
    val sent =
      if includeBody && !bodyForbidden(response) && body.nonEmpty then
        body
      else
        Array.emptyByteArray
    writeHead(response, keepAlive, body.length.toLong, sent)

  /**
    * Write the response to `conn`: [[serialize]]'s bytes, assembled in a pooled buffer instead of a
    * new array per response, so a response allocates no buffer for its head and body. Bodies too
    * large to keep a buffer for are written after their head instead. Returns false when the
    * connection is gone.
    */
  def write(
      conn: SocketConnection,
      response: Response,
      keepAlive: Boolean,
      includeBody: Boolean
  ): Boolean =
    val body = response.content.toContentBytes
    val sent =
      if includeBody && !bodyForbidden(response) && body.nonEmpty then
        body
      else
        Array.emptyByteArray
    val contentType = contentTypeOf(response)
    val measure     = HeadBytes(null)
    emitHead(measure, response, keepAlive, body.length.toLong, contentType)
    val headLength = measure.pos
    val total      = headLength + sent.length
    if total > MaxPooledBytes then
      val head = new Array[Byte](headLength)
      emitHead(HeadBytes(head), response, keepAlive, body.length.toLong, contentType)
      conn.write(head) && (sent.isEmpty || conn.write(sent))
    else
      var buf = sendBuffers.borrow()
      if buf.length < total then
        buf = new Array[Byte](total)
      try
        emitHead(HeadBytes(buf), response, keepAlive, body.length.toLong, contentType)
        System.arraycopy(sent, 0, buf, headLength, sent.length)
        conn.write(buf, 0, total)
      finally
        if buf.length <= MaxPooledBytes then
          sendBuffers.release(buf)

  end write

  // Send buffers up to this size are pooled; larger responses write their body from its own array
  private final val MaxPooledBytes = 1 << 16
  private val sendBuffers = ScratchPool(ScratchPool.DefaultMax, () => new Array[Byte](4096))

  // 1xx, 204, and 304 responses must not carry a message body or Content-Length.
  def bodyForbidden(response: Response): Boolean =
    val code = response.status.code
    code == 204 || code == 304 || (code >= 100 && code < 200)

  /** The status line and headers of a response whose body has `contentLength` bytes. */
  def serializeHead(response: Response, keepAlive: Boolean, contentLength: Long): Array[Byte] =
    writeHead(response, keepAlive, contentLength, Array.emptyByteArray)

  // The Content-Type to write: an explicit header wins over the content's own type. Null when the
  // response has no body or no type.
  private def contentTypeOf(response: Response): String =
    if bodyForbidden(response) then
      null
    else
      response
        .headers
        .getOrElse(HttpHeader.ContentType, response.content.contentType.map(_.value).orNull)

  /**
    * The head followed by `body`, in one array of exactly their size. The head is measured in one
    * pass and written in a second, straight to ISO-8859-1 bytes: a `StringBuilder` would allocate
    * char arrays above the size Boehm serves from per-thread free lists (about 400 bytes), and
    * those allocations all take its global lock.
    */
  private def writeHead(
      response: Response,
      keepAlive: Boolean,
      contentLength: Long,
      body: Array[Byte]
  ): Array[Byte] =
    val contentType = contentTypeOf(response)
    val measure     = HeadBytes(null)
    emitHead(measure, response, keepAlive, contentLength, contentType)
    val out = new Array[Byte](measure.pos + body.length)
    emitHead(HeadBytes(out), response, keepAlive, contentLength, contentType)
    System.arraycopy(body, 0, out, measure.pos, body.length)
    out

  private def emitHead(
      w: HeadBytes,
      response: Response,
      keepAlive: Boolean,
      contentLength: Long,
      contentType: String
  ): Unit =
    w.bytes(StatusLinePrefix)
      .number(response.status.code)
      .bytes(Space)
      .latin1(response.status.reason)
      .crlf()
    // Copy response headers, but skip the ones we set explicitly below to avoid duplicates.
    response
      .headers
      .foreachEntry { (name, value) =>
        if !isManagedHeader(name) then
          w.latin1(name).bytes(ColonSpace).latin1(value).crlf()
      }
    if !bodyForbidden(response) then
      // Prefer an explicitly-set Content-Type header over the content's default type.
      if contentType != null then
        w.bytes(ContentTypePrefix).latin1(contentType).crlf()
      w.bytes(ContentLengthPrefix).number(contentLength).crlf()
    w.bytes(
        if keepAlive then
          ConnectionKeepAlive
        else
          ConnectionClose
      )
      .crlf()
    w.crlf()

  end emitHead

  // The fixed parts of a head, as bytes. Passing string literals to HeadBytes instead made Scala
  // Native allocate a copy of each literal's chars on every call
  private def latin1Bytes(s: String): Array[Byte] = s.getBytes(StandardCharsets.ISO_8859_1)
  private val StatusLinePrefix                    = latin1Bytes("HTTP/1.1 ")
  private val Space                               = latin1Bytes(" ")
  private val ColonSpace                          = latin1Bytes(": ")
  private val ContentTypePrefix                   = latin1Bytes(s"${HttpHeader.ContentType}: ")
  private val ContentLengthPrefix                 = latin1Bytes(s"${HttpHeader.ContentLength}: ")
  private val ConnectionKeepAlive = latin1Bytes(s"${HttpHeader.Connection}: keep-alive")
  private val ConnectionClose     = latin1Bytes(s"${HttpHeader.Connection}: close")

  /**
    * Writes a response head as ISO-8859-1 bytes into `out`, or only counts them when `out` is null.
    * A char above 0xff becomes `?`, as the Charset encoder does (header values are validated, so
    * none are expected).
    */
  private final class HeadBytes(out: Array[Byte]):
    var pos = 0

    def latin1(s: String): HeadBytes =
      if out == null then
        pos += s.length
      else
        var i = 0
        while i < s.length do
          val c = s.charAt(i)
          out(pos) =
            if c <= 0xff then
              c.toByte
            else
              '?'.toByte
          pos += 1
          i += 1
      this

    def bytes(b: Array[Byte]): HeadBytes =
      if out != null then
        System.arraycopy(b, 0, out, pos, b.length)
      pos += b.length
      this

    def number(v: Long): HeadBytes =
      if v < 0 then
        latin1(v.toString)
      else
        var digits = 1
        var p      = 10L
        while digits < 19 && v >= p do
          digits += 1
          p *= 10
        if out != null then
          var x = v
          var i = pos + digits - 1
          while i >= pos do
            out(i) = ('0' + (x % 10).toInt).toByte
            x /= 10
            i -= 1
        pos += digits
        this

    def crlf(): HeadBytes =
      if out != null then
        out(pos) = '\r'
        out(pos + 1) = '\n'
      pos += 2
      this

  end HeadBytes

  // The writer frames every response itself, so a handler's Transfer-Encoding is dropped: next to
  // the writer's Content-Length it would let a client or proxy read a different body length
  private def isManagedHeader(name: String): Boolean =
    HttpMultiMap.equalsIgnoreCase(name, HttpHeader.ContentType) ||
      HttpMultiMap.equalsIgnoreCase(name, HttpHeader.ContentLength) ||
      HttpMultiMap.equalsIgnoreCase(name, HttpHeader.Connection) ||
      HttpMultiMap.equalsIgnoreCase(name, HttpHeader.TransferEncoding)

  /**
    * Serialize the status line + headers for a streamed response (SSE or `Response.byteStream`):
    * `Transfer-Encoding: chunked` and no `Content-Length`. The body is then written as chunks via
    * [[chunk]] / [[finalChunk]]. Mirrors the Netty/Node SSE response. Without `chunked`, for an
    * HTTP/1.0 client, the body is written as it is and ends when the connection closes.
    */
  def serializeStreamHeaders(
      response: Response,
      keepAlive: Boolean,
      chunked: Boolean = true
  ): Array[Byte] =
    val sb = StringBuilder()
    // SSE is never cached; another stream may choose its own policy
    val ownCacheControl = response.isByteStream && response.hasHeader(HttpHeader.CacheControl)
    sb.append("HTTP/1.1 ")
      .append(response.status.code)
      .append(" ")
      .append(response.status.reason)
      .append("\r\n")
    response
      .headers
      .entries
      .foreach { case (name, value) =>
        if !isManagedHeader(name) &&
          (ownCacheControl || !name.equalsIgnoreCase(HttpHeader.CacheControl))
        then
          sb.append(name).append(": ").append(value).append("\r\n")
      }
    sb.append(HttpHeader.ContentType)
      .append(": ")
      .append(response.streamedContentType)
      .append("\r\n")
    if !ownCacheControl then
      sb.append(HttpHeader.CacheControl).append(": no-cache\r\n")
    if chunked then
      sb.append(HttpHeader.TransferEncoding).append(": chunked\r\n")
    sb.append(HttpHeader.Connection)
      .append(": ")
      .append(
        if keepAlive then
          "keep-alive"
        else
          "close"
      )
      .append("\r\n")
    sb.append("\r\n")
    sb.toString.getBytes(StandardCharsets.ISO_8859_1)

  end serializeStreamHeaders

  /**
    * One HTTP chunked-transfer chunk: `<hex-length>\r\n<data>\r\n`. Empty data yields no bytes (a
    * zero-length chunk would prematurely terminate the body).
    */
  def chunk(data: Array[Byte]): Array[Byte] =
    if data.isEmpty then
      Array.emptyByteArray
    else
      val header = s"${Integer.toHexString(data.length)}\r\n".getBytes(StandardCharsets.ISO_8859_1)
      val out    = java.util.Arrays.copyOf(header, header.length + data.length + CRLF.length)
      System.arraycopy(data, 0, out, header.length, data.length)
      System.arraycopy(CRLF, 0, out, header.length + data.length, CRLF.length)
      out

  /** The interim response to `Expect: 100-continue`. */
  val Continue100: Array[Byte] = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(
    StandardCharsets.ISO_8859_1
  )

  /** The terminating zero-length chunk that ends a chunked body. */
  val finalChunk: Array[Byte] = "0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)

  private val CRLF: Array[Byte] = "\r\n".getBytes(StandardCharsets.ISO_8859_1)

end HttpResponseWriter
