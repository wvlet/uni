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

/** The origin (scheme, host, and port) of an HTTP URI, which decides where credentials may go */
private[uni] object HttpOrigin:

  private val httpPorts      = Map("http" -> 80, "https" -> 443)
  private val webSocketPorts = Map("ws" -> 80, "wss" -> 443)

  /**
    * `scheme://host:port` in lower case with the default port filled in, or None when `uri` is not
    * an absolute `http` or `https` URI
    */
  def of(uri: String): Option[String] = originOf(uri, httpPorts)

  private def originOf(uri: String, defaultPorts: Map[String, Int]): Option[String] =
    val sep = uri.indexOf("://")
    if sep <= 0 then
      None
    else
      val scheme = uri.substring(0, sep).toLowerCase
      defaultPorts
        .get(scheme)
        .flatMap { default =>
          val authority    = uri.substring(sep + 3).takeWhile(c => c != '/' && c != '?' && c != '#')
          val hostPort     = authority.substring(authority.lastIndexOf('@') + 1).toLowerCase
          val (host, rest) =
            if hostPort.startsWith("[") then
              val end = hostPort.indexOf(']')
              if end < 0 then
                ("", "")
              else
                hostPort.splitAt(end + 1)
            else
              hostPort.span(_ != ':')
          val port =
            if rest.isEmpty || rest == ":" then
              Some(default)
            else if rest.startsWith(":") then
              rest.substring(1).toIntOption
            else
              None
          if host.isEmpty then
            None
          else
            port.map(p => s"${scheme}://${host}:${p}")
        }
    end if

  end originOf

  /**
    * `host:port` of an absolute `http`, `https`, `ws`, or `wss` URI, for error messages. It leaves
    * out the path, query, and user info, which can hold credentials.
    */
  def hostAndPort(uri: String): Option[String] = originOf(uri, httpPorts ++ webSocketPorts).map(o =>
    o.substring(o.indexOf("://") + 3)
  )

  /**
    * True when `location`, as found in a redirect from `from`, stays on the origin of `from`. A
    * relative location does; a scheme-relative one (`//host/path`) is compared with its host.
    */
  def isSameOrigin(from: String, location: String): Boolean =
    val target =
      if location.startsWith("//") then
        Some(s"${from.takeWhile(_ != ':')}:${location}")
      // Anything with a scheme or a backslash (which browsers read as `/`) counts as absolute, so
      // `https:/host` or `/\host` can't pass as relative
      else if location.matches("""(?s)[A-Za-z][A-Za-z0-9+.\-]*:.*""") || location.contains('\\')
      then
        Some(location)
      else
        None
    target match
      case None =>
        true
      case Some(t) =>
        val origin = of(from)
        origin.isDefined && of(t) == origin

  /** API keys and session tokens, which a browser forwards to any redirect target */
  val apiKeyHeaders: Seq[String] = Seq("x-api-key", "x-goog-api-key", "x-amz-security-token")

  /**
    * Request headers that carry credentials, which a redirect to another origin must not forward
    * and an access log must not show
    */
  val credentialHeaders: Seq[String] =
    Seq(HttpHeader.Authorization, HttpHeader.Cookie, HttpHeader.ProxyAuthorization) ++ apiKeyHeaders

  /**
    * The request to send to a redirect's `location`: the same request at `location` resolved
    * against the request URI, without its credential headers when the redirect leaves the origin,
    * as browsers and curl do
    */
  def redirectRequest(original: HttpRequest, location: String): HttpRequest =
    val target = original.withUri(resolve(original.fullUri, location)).withQueryParams(Map.empty)
    if isSameOrigin(original.uri, location) then
      target
    else
      credentialHeaders.foldLeft(target)((r, h) => r.removeHeader(h))

  /**
    * `reference` resolved against the absolute URI `base`, as in RFC 3986 section 5.2.
    * `java.net.URI.resolve` follows RFC 2396, which resolves `x` against `http://h` to `http://hx`.
    * When `base` is not absolute, `reference` is returned as is.
    */
  def resolve(base: String, reference: String): String =
    val sep = base.indexOf("://")
    if reference.matches("""(?s)[A-Za-z][A-Za-z0-9+.\-]*:.*""") || sep <= 0 then
      reference
    else
      val scheme    = base.substring(0, sep)
      val afterAuth = base.indexWhere(c => c == '/' || c == '?' || c == '#', sep + 3)
      val authority =
        if afterAuth < 0 then
          base
        else
          base.substring(0, afterAuth)
      val rest =
        if afterAuth < 0 then
          ""
        else
          base.substring(afterAuth)
      val basePath  = rest.takeWhile(c => c != '?' && c != '#')
      val baseQuery = rest.drop(basePath.length).takeWhile(_ != '#')
      if reference.startsWith("//") then
        s"${scheme}:${reference}"
      else if reference.isEmpty || reference.startsWith("#") then
        s"${authority}${basePath}${baseQuery}${reference}"
      else if reference.startsWith("?") then
        s"${authority}${basePath}${reference}"
      else
        val refPath   = reference.takeWhile(c => c != '?' && c != '#')
        val refSuffix = reference.drop(refPath.length)
        val merged    =
          if refPath.startsWith("/") then
            refPath
          else if basePath.isEmpty then
            s"/${refPath}"
          else
            s"${basePath.substring(0, basePath.lastIndexOf('/') + 1)}${refPath}"
        s"${authority}${removeDotSegments(merged)}${refSuffix}"
    end if

  end resolve

  /** RFC 3986 section 5.2.4 for an absolute path */
  private def removeDotSegments(path: String): String =
    val segments = path.split("/", -1).toList.drop(1)
    var stack    = List.empty[String]
    segments
      .zipWithIndex
      .foreach { (seg, i) =>
        val last = i == segments.length - 1
        seg match
          case "." =>
            if last then
              stack = "" :: stack
          case ".." =>
            stack = stack.drop(1)
            if last then
              stack = "" :: stack
          case s =>
            stack = s :: stack
      }
    stack.reverse.mkString("/", "/", "")

end HttpOrigin
