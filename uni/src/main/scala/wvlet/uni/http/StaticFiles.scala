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

import wvlet.uni.io.{FileType, IOPath}
import wvlet.uni.rx.Rx
import wvlet.uni.util.ULID

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
  * Serves files under a root directory, e.g. a built web frontend next to an API:
  * {{{
  * Http.server.withFilter(StaticFiles("dist").withSpaFallback(true)).withRxHandler(api)
  * }}}
  *
  * A `GET` for an existing file under `root` returns it; every other request goes to the next
  * handler. It is safe by default: paths with `..`, `\`, `:`, NUL or control characters, symbolic
  * links below the root, dotfiles (except `.well-known/`), and directories without an index file
  * are never served. Every file response sets `X-Content-Type-Options: nosniff`.
  *
  * Each file response carries a strong `ETag` derived from the file's size and modification time,
  * and `Cache-Control: no-cache` by default, so browsers revalidate on each load and a matching
  * `If-None-Match` gets `304 Not Modified` without the file being read.
  *
  * A single byte range (`Range: bytes=0-1023`, `bytes=1024-`, or `bytes=-512`) gets `206 Partial
  * Content`, so media can seek and downloads resume; `If-Range` must match the ETag. Several ranges
  * of up to 1 MiB in total get one `multipart/byteranges` response, and larger or overlapping ones
  * the whole file. Files are streamed from disk in bounded chunks rather than read into memory. It
  * runs on the JVM, Node.js, and Scala Native, and fails at construction in a browser.
  *
  * @param root
  *   the directory to serve. A relative path resolves against the current directory. It is read on
  *   each request, so it may be created after the server starts
  */
case class StaticFiles(
    root: String,
    // Serve indexFile for a GET that accepts text/html when the next handler answers 404
    spaFallback: Boolean = false,
    // Serve files and directories whose name starts with '.' (`.well-known` is always served)
    dotfiles: Boolean = false,
    indexFile: String = "index.html",
    // Content-Type by lower-case file extension; others are application/octet-stream
    contentTypes: Map[String, ContentType] = StaticFiles.defaultContentTypes,
    // Cache-Control of every file response; None sends no Cache-Control
    cacheControl: Option[String] = Some("no-cache")
) extends RxHttpFilter:
  require(
    StaticFilesCompat.hasFileSystem,
    "StaticFiles needs a file system: use it on the JVM, Node.js, or Scala Native"
  )

  require(
    StaticFiles.isSafeSegment(indexFile, dotfiles = false),
    s"indexFile must be a plain file name: ${indexFile}"
  )

  // Fail at construction, not on every request, when the value could split the response
  cacheControl.foreach(HttpServerSecurity.validateHeader(HttpHeader.CacheControl, _))

  private lazy val rootPath: IOPath =
    val p   = IOPath.parse(root)
    val abs =
      if p.isAbsolute then
        p
      else
        StaticFilesCompat.currentDirectory.resolve(p)
    abs.normalize

  def withSpaFallback(enabled: Boolean): StaticFiles = copy(spaFallback = enabled)
  def noSpaFallback: StaticFiles                     = withSpaFallback(false)
  def withDotfiles(enabled: Boolean): StaticFiles    = copy(dotfiles = enabled)
  def noDotfiles: StaticFiles                        = withDotfiles(false)
  def withIndexFile(name: String): StaticFiles       = copy(indexFile = name)

  /** Set the Cache-Control of every file response, e.g. `max-age=3600`. */
  def withCacheControl(value: String): StaticFiles = copy(cacheControl = Some(value))

  def noCacheControl: StaticFiles = copy(cacheControl = None)

  /** Add or override the Content-Type for a file extension (without the dot). */
  def withContentType(extension: String, contentType: ContentType): StaticFiles = copy(
    contentTypes = contentTypes + (extension.toLowerCase -> contentType)
  )

  override def apply(request: Request, next: RxHttpHandler): Rx[Response] =
    if request.method != HttpMethod.GET then
      next.handle(request)
    else
      serve(request) match
        case Some(response) =>
          Rx.single(response)
        case None if spaFallback && acceptsHtml(request) =>
          next
            .handle(request)
            .map { response =>
              if response.status == HttpStatus.NotFound_404 then
                serveFile("/", request.headers).getOrElse(response)
              else
                response
            }
        case None =>
          next.handle(request)

  /** The response for a URL path, or None when no servable file matches it. */
  def serve(urlPath: String): Option[Response] = serveFile(urlPath, HttpMultiMap.empty)

  /**
    * The response for a request's path, or None when no servable file matches it. A matching
    * `If-None-Match` gives `304 Not Modified`, and a single `Range` gives `206 Partial Content` (or
    * `416` when it starts past the end of the file).
    */
  def serve(request: Request): Option[Response] = serveFile(request.path, request.headers)

  private def serveFile(urlPath: String, headers: HttpMultiMap): Option[Response] = StaticFiles
    .segments(urlPath, dotfiles)
    .flatMap { (segments, isDirectory) =>
      // A directory is served only with a trailing slash, so relative URLs in its index resolve
      findFile(
        if isDirectory then
          segments :+ indexFile
        else
          segments
      )
    }
    .flatMap((path, stat) => file(path, stat, headers))

  /**
    * The file at `segments` under the root, when every component exists and none is a symbolic
    * link. Each component is checked with lstat, so a link anywhere below the root is refused.
    */
  private def findFile(segments: Seq[String]): Option[(IOPath, StaticFileStat)] =
    var path  = rootPath
    var stat  = StaticFileStat(FileType.NotFound, 0L, 0L)
    var found = segments.nonEmpty
    val it    = segments.iterator
    while found && it.hasNext do
      path = IOPath(path.segments :+ it.next(), path.isAbsolute)
      // lstat: a link, junction, or other reparse point fails both checks
      stat = StaticFilesCompat.stat(path)
      found =
        if it.hasNext then
          stat.fileType == FileType.Directory
        else
          stat.fileType == FileType.File
    Option.when(found)((path, stat))

  /** The file as a response, or None when it can't be read (permissions, deleted meanwhile). */
  private def file(path: IOPath, stat: StaticFileStat, headers: HttpMultiMap): Option[Response] =
    val etag = StaticFiles.etag(stat)
    if headers.get(HttpHeader.IfNoneMatch).exists(StaticFiles.matchesETag(_, etag)) then
      // The client's copy is current, so the file is not opened
      Some(withFileHeaders(Response.notModified, etag))
    else if !StaticFilesCompat.canRead(path) then
      None
    else
      val contentType = contentTypes.getOrElse(
        path.extension.toLowerCase,
        ContentType.ApplicationOctetStream
      )
      // If-Range: honor the Range only while the client's partial copy is still this version
      val range = headers
        .get(HttpHeader.Range)
        .filter(_ => headers.get(HttpHeader.IfRange).forall(_.trim == etag))
        .map(StaticFiles.parseRange(_, stat.size))
        .getOrElse(StaticFiles.ByteRange.Full)
      val response =
        range match
          case StaticFiles.ByteRange.Full =>
            Response.ok(content(path, 0, stat.size, contentType))
          case StaticFiles.ByteRange.Partial(start, end) =>
            Response(HttpStatus.PartialContent_206)
              .withContent(content(path, start, end - start + 1, contentType))
              .addHeader(HttpHeader.ContentRange, s"bytes ${start}-${end}/${stat.size}")
          case StaticFiles.ByteRange.Multiple(parts) =>
            Response(HttpStatus.PartialContent_206).withContent(
              StaticFiles.multipart(path, parts, stat.size, contentType)
            )
          case StaticFiles.ByteRange.Unsatisfiable =>
            Response(HttpStatus.RangeNotSatisfiable_416).addHeader(
              HttpHeader.ContentRange,
              s"bytes */${stat.size}"
            )
      Some(withFileHeaders(response, etag))
    end if

  end file

  private def content(path: IOPath, offset: Long, length: Long, contentType: ContentType) =
    if length == 0 then
      HttpContent.Empty
    else
      HttpContent.FileContent(path, offset, length, Some(contentType))

  private def withFileHeaders(response: Response, etag: String): Response =
    val r = response
      .addHeader("X-Content-Type-Options", "nosniff")
      .addHeader(HttpHeader.ETag, etag)
      .addHeader(HttpHeader.AcceptRanges, "bytes")
    cacheControl.fold(r)(r.addHeader(HttpHeader.CacheControl, _))

  private def acceptsHtml(request: Request): Boolean = request
    .headers
    .get(HttpHeader.Accept)
    .exists(_.toLowerCase.contains("text/html"))

end StaticFiles

/**
  * What [[StaticFiles]] needs from lstat: the type, size, and mtime in epoch nanoseconds, as
  * precise as the platform reports it.
  */
private[http] case class StaticFileStat(fileType: FileType, size: Long, lastModifiedNanos: Long)

object StaticFiles:

  /**
    * A strong entity tag from the file's size and mtime, as nginx does. It needs no read of the
    * file, so a 304 stays cheap and the tag works for responses that stream the file.
    */
  private[http] def etag(stat: StaticFileStat): String =
    s"\"${stat.size.toHexString}-${stat.lastModifiedNanos.toHexString}\""

  /**
    * Whether an `If-None-Match` value matches `etag`, by the weak comparison RFC 9110 specifies for
    * it: `*`, or any listed tag with or without the `W/` prefix.
    */
  private[http] def matchesETag(ifNoneMatch: String, etag: String): Boolean =
    ifNoneMatch.trim == "*" || ifNoneMatch.split(',').exists(_.trim.stripPrefix("W/") == etag)

  /** What a `Range` header selects from a file. */
  private[http] enum ByteRange:
    // No usable Range: serve the whole file with 200
    case Full
    // Bytes start to end, both inclusive
    case Partial(start: Long, end: Long)
    // Two or more ranges without overlaps, in the order of the request
    case Multiple(parts: Seq[Partial])
    // A valid range that selects nothing of the file: 416
    case Unsatisfiable

  // Limits of a multipart response, whose body is built in memory
  private[http] val MaxRanges: Int          = 16
  private[http] val MaxMultipartBytes: Long = 1024 * 1024
  // Many ranges are read only to be refused, so don't even parse a long list
  private val MaxRangeHeaderLength: Int = 1024

  /**
    * Parse a `Range` header for a file of `size` bytes. Another unit or bad syntax gives `Full`,
    * and so do several ranges that overlap, are too many, or select too much: RFC 9110 lets a
    * server answer any `Range` with the whole representation.
    */
  private[http] def parseRange(value: String, size: Long): ByteRange =
    val v = value.trim
    if !v.regionMatches(true, 0, "bytes=", 0, 6) || v.length > MaxRangeHeaderLength then
      ByteRange.Full
    else
      // A list may have empty elements, as in "0-1,,4-5"
      val specs = v.substring(6).split(',').toSeq.map(_.trim).filter(_.nonEmpty)
      if specs.isEmpty || specs.size > MaxRanges then
        ByteRange.Full
      else
        val ranges = specs.map(parseSpec(_, size))
        if ranges.contains(ByteRange.Full) then
          ByteRange.Full
        else
          ranges.collect { case p: ByteRange.Partial =>
            p
          } match
            case Seq() =>
              ByteRange.Unsatisfiable
            case Seq(single) =>
              single
            case parts =>
              val sorted   = parts.sortBy(_.start)
              val overlaps = sorted.zip(sorted.tail).exists((a, b) => b.start <= a.end)
              if overlaps || parts.map(rangeLength).sum > MaxMultipartBytes then
                ByteRange.Full
              else
                ByteRange.Multiple(parts)

  end parseRange

  private def rangeLength(p: ByteRange.Partial): Long = p.end - p.start + 1

  /** One element of a range list. `Full` for bad syntax. */
  private def parseSpec(spec: String, size: Long): ByteRange =
    def number(s: String): Option[Long] =
      Option.when(s.nonEmpty && s.forall(c => c >= '0' && c <= '9'))(s.toLongOption).flatten
    spec.indexOf('-') match
      case -1 =>
        ByteRange.Full
      case 0 =>
        // -n: the last n bytes
        number(spec.substring(1)) match
          case Some(n) if n > 0 && size > 0 =>
            ByteRange.Partial(math.max(0L, size - n), size - 1)
          case Some(_) =>
            ByteRange.Unsatisfiable
          case None =>
            ByteRange.Full
      case dash =>
        val first = number(spec.substring(0, dash).trim)
        val rest  = spec.substring(dash + 1).trim
        val last  =
          if rest.isEmpty then
            Some(Long.MaxValue)
          else
            number(rest)
        (first, last) match
          case (Some(a), Some(b)) if b >= a =>
            if a >= size then
              ByteRange.Unsatisfiable
            else
              ByteRange.Partial(a, math.min(b, size - 1))
          case _ =>
            ByteRange.Full
    end match

  end parseSpec

  /** The `multipart/byteranges` body with the given parts of a file (RFC 9110, 14.6). */
  private def multipart(
      path: IOPath,
      parts: Seq[ByteRange.Partial],
      size: Long,
      contentType: ContentType
  ): HttpContent =
    val boundary               = s"uni-${ULID.newULIDString}"
    val out                    = ByteArrayOutputStream()
    def write(s: String): Unit =
      val bytes = s.getBytes(StandardCharsets.UTF_8)
      out.write(bytes, 0, bytes.length)
    parts.foreach { p =>
      write(s"--${boundary}\r\n${HttpHeader.ContentType}: ${contentType.value}\r\n")
      write(s"${HttpHeader.ContentRange}: bytes ${p.start}-${p.end}/${size}\r\n\r\n")
      val bytes = StaticFilesCompat.readRange(path, p.start, rangeLength(p))
      out.write(bytes, 0, bytes.length)
      write("\r\n")
    }
    write(s"--${boundary}--\r\n")
    HttpContent.bytes(out.toByteArray, ContentType(s"multipart/byteranges; boundary=${boundary}"))

  private val utf8Text = Seq(
    "html"        -> "text/html",
    "htm"         -> "text/html",
    "css"         -> "text/css",
    "js"          -> "text/javascript",
    "mjs"         -> "text/javascript",
    "txt"         -> "text/plain",
    "xml"         -> "application/xml",
    "json"        -> "application/json",
    "map"         -> "application/json",
    "svg"         -> "image/svg+xml",
    "webmanifest" -> "application/manifest+json"
  ).map((ext, t) => ext -> ContentType(s"${t}; charset=utf-8"))

  private val binary = Seq(
    "png"   -> "image/png",
    "jpg"   -> "image/jpeg",
    "jpeg"  -> "image/jpeg",
    "gif"   -> "image/gif",
    "webp"  -> "image/webp",
    "avif"  -> "image/avif",
    "ico"   -> "image/x-icon",
    "woff"  -> "font/woff",
    "woff2" -> "font/woff2",
    "ttf"   -> "font/ttf",
    "otf"   -> "font/otf",
    "wasm"  -> "application/wasm",
    "pdf"   -> "application/pdf",
    "mp4"   -> "video/mp4",
    "webm"  -> "video/webm",
    "mp3"   -> "audio/mpeg"
  ).map((ext, t) => ext -> ContentType(t))

  /** Content types for the extensions of a typical web build. */
  val defaultContentTypes: Map[String, ContentType] = (utf8Text ++ binary).toMap

  /**
    * Split a URL path into decoded file name segments, and whether it names a directory (ends with
    * `/`). None when any segment is unsafe to map onto a file system.
    */
  private[http] def segments(urlPath: String, dotfiles: Boolean): Option[(Seq[String], Boolean)] =
    if !urlPath.startsWith("/") then
      None
    else
      val rest        = urlPath.substring(1)
      val isDirectory = rest.isEmpty || rest.endsWith("/")
      val raw         =
        if rest.isEmpty then
          Seq.empty
        else
          rest.stripSuffix("/").split("/", -1).toSeq
      val decoded = raw.map(percentDecode)
      if decoded.forall(_.isDefined) then
        val names = decoded.flatten
        // `.well-known` (RFC 8615) is public by design, so it stays served without dotfiles
        val safe = names
          .zipWithIndex
          .forall { (name, i) =>
            isSafeSegment(name, dotfiles || (i == 0 && name == ".well-known"))
          }
        Option.when(safe)((names, isDirectory))
      else
        None

  // Names Windows can't open (Paths.get throws) or silently aliases to another name
  private val windowsReserved = Set('<', '>', '"', '|', '?', '*')
  // An 8.3 short name such as GIT~1, which on NTFS can alias a hidden `.git`
  private val shortNameAlias = ".*~[0-9].*".r

  private[http] def isSafeSegment(name: String, dotfiles: Boolean): Boolean =
    name.nonEmpty && name != "." && name != ".." &&
      (dotfiles || !name.startsWith(".")) && !name.endsWith(".") && !name.endsWith(" ") &&
      !shortNameAlias.matches(name) &&
      name.forall(c =>
        c >= ' ' && c != '\u007f' && c != '/' && c != '\\' && c != ':' &&
          !windowsReserved.contains(c)
      )

  /** Decode `%XX` escapes as UTF-8. None for a malformed escape. */
  private[http] def percentDecode(s: String): Option[String] =
    if !s.contains('%') then
      Some(s)
    else
      val out = ByteArrayOutputStream()
      var i   = 0
      var ok  = true
      while ok && i < s.length do
        if s.charAt(i) == '%' then
          val (h1, h2) =
            if i + 2 < s.length then
              (hex(s.charAt(i + 1)), hex(s.charAt(i + 2)))
            else
              (-1, -1)
          if h1 >= 0 && h2 >= 0 then
            out.write(h1 * 16 + h2)
            i += 3
          else
            ok = false
        else
          // Copy the run up to the next escape at once, keeping surrogate pairs together
          val end =
            s.indexOf('%', i) match
              case -1 =>
                s.length
              case n =>
                n
          val bytes = s.substring(i, end).getBytes(StandardCharsets.UTF_8)
          out.write(bytes, 0, bytes.length)
          i = end
      Option.when(ok)(String(out.toByteArray, StandardCharsets.UTF_8))

  private def hex(c: Char): Int =
    if c >= '0' && c <= '9' then
      c - '0'
    else if c >= 'a' && c <= 'f' then
      c - 'a' + 10
    else if c >= 'A' && c <= 'F' then
      c - 'A' + 10
    else
      -1

end StaticFiles
