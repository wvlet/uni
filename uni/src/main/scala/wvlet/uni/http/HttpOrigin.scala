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

  /**
    * `scheme://host:port` in lower case with the default port filled in, or None when `uri` is not
    * an absolute `http` or `https` URI
    */
  def of(uri: String): Option[String] =
    val sep = uri.indexOf("://")
    if sep <= 0 then
      None
    else
      val scheme      = uri.substring(0, sep).toLowerCase
      val defaultPort =
        scheme match
          case "http" =>
            Some(80)
          case "https" =>
            Some(443)
          case _ =>
            None
      defaultPort.flatMap { default =>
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

  end of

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

  /** Headers that carry credentials, which a redirect to another origin must not forward */
  private val credentialHeaders = Seq(
    HttpHeader.Authorization,
    HttpHeader.Cookie,
    HttpHeader.ProxyAuthorization
  )

  /**
    * The request to send to a redirect's `location`: the same request, without its credential
    * headers when the redirect leaves the origin, as browsers and curl do
    */
  def redirectRequest(original: HttpRequest, location: String): HttpRequest =
    val target = original.withUri(location)
    if isSameOrigin(original.uri, location) then
      target
    else
      credentialHeaders.foldLeft(target)((r, h) => r.removeHeader(h))

end HttpOrigin
