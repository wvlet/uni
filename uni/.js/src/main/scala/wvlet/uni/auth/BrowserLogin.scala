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
package wvlet.uni.auth

import org.scalajs.dom
import wvlet.uni.http.Request
import wvlet.uni.rx.Rx

/**
  * Browser login with the authorization code flow and PKCE. [[start]] sends the page to the
  * provider; on the page at `redirectUri`, [[complete]] exchanges the code for tokens. The pending
  * request (with its PKCE verifier) waits in `sessionStorage`, which only this tab can read; the
  * tokens are not stored by the browser.
  */
object BrowserLogin:
  private val PendingKey = "wvlet.uni.auth.pending"

  /** Keeps a new authorization request and sends the page to the provider */
  def start(
      client: OAuthClient,
      redirectUri: String,
      scopes: Seq[String] = Seq("openid"),
      params: Map[String, String] = Map.empty
  ): Unit =
    val request = client.authorizationRequest(redirectUri, scopes, params)
    dom.window.sessionStorage.setItem(PendingKey, request.toJSON)
    dom.window.location.assign(request.url)

  /** True when this page is the provider's redirect back for a pending login */
  def isCallback: Boolean =
    val query = Request.parseQueryString(dom.window.location.search.stripPrefix("?"))
    dom.window.sessionStorage.getItem(PendingKey) != null && query.contains("state") &&
    (query.contains("code") || query.contains("error"))

  /**
    * Exchanges the code in this page's URL for tokens. The pending request is removed first, so a
    * code is used once, and `code` and `state` are removed from the address bar and history.
    */
  def complete(client: OAuthClient): Rx[OAuthTokens] =
    val href    = dom.window.location.href
    val pending = Option(dom.window.sessionStorage.getItem(PendingKey)).flatMap(
      AuthorizationRequest.fromJSON
    )
    dom.window.sessionStorage.removeItem(PendingKey)
    val loc = dom.window.location
    dom.window.history.replaceState(null, "", s"${loc.pathname}${loc.hash}")
    pending match
      case Some(request) =>
        client.completeAuthorization(request, href)
      case None =>
        Rx.exception(OAuthException(OAuthException.InvalidState, "No login is pending"))

end BrowserLogin
