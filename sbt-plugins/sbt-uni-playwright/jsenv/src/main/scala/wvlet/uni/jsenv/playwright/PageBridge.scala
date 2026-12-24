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
package wvlet.uni.jsenv.playwright

import com.google.gson.{Gson, GsonBuilder, JsonObject}
import com.microsoft.playwright.{CDPSession, Page}

import java.util.{List as JList, Map as JMap}

/**
  * Calls the control interface that [[JsBridge]] installs in the page. Use it only on the engine's
  * worker thread.
  */
private[playwright] trait PageBridge:
  /** Call a method of the control interface and return its result as Java collections. */
  protected def call(method: String, args: Option[Object] = None): Object

  /** True once the page has installed the control interface. */
  def isReady: Boolean

  /** Deliver messages to the running JS. */
  def sendBatch(msgs: JList[String]): Unit = call("sendBatch", Some(msgs))

  /** Settle page commands. */
  def resolveBatch(results: JList[Object]): Unit = call("resolveBatch", Some(results))

  /** Take everything the page has buffered since the last call. */
  def fetch(): JMap[String, Object] =
    call("fetch") match
      case m: JMap[?, ?] =>
        m.asInstanceOf[JMap[String, Object]]
      case _ =>
        java.util.Collections.emptyMap[String, Object]()

end PageBridge

private[playwright] object PageBridge:

  def apply(page: Page): PageBridge =
    if page.context().browser().browserType().name() == "chromium" then
      ChromiumBridge(page)
    else
      EvaluateBridge(page)

  /**
    * Uses `Runtime.evaluate`, which answers with the plain result. `page.evaluate` waits for a
    * promise of it instead, and while `window.open` blocks the page, Chromium can collect that
    * promise after the function ran: the call fails and what `fetch` took is lost.
    */
  private class ChromiumBridge(page: Page) extends PageBridge:
    private val gson: Gson = GsonBuilder().serializeNulls().create()

    // A crashed page never answers, so end the call that waits for it and make later ones fail
    private var crashed = false
    page.onCrash { _ =>
      crashed = true
      failCrashed()
    }

    // Opened after onCrash is set, as it dispatches events
    private val cdp: CDPSession = page.context().newCDPSession(page)

    private def failCrashed(): Nothing = throw RuntimeException("The Playwright page crashed")

    override def isReady: Boolean = java
      .lang
      .Boolean
      .TRUE
      .equals(evaluate(s"!!${JsBridge.controlInterface}"))

    override protected def call(method: String, args: Option[Object]): Object = evaluate(
      s"${JsBridge.controlInterface}.${method}(${args.map(gson.toJson).getOrElse("")})"
    )

    private def evaluate(expression: String): Object =
      if crashed then
        failCrashed()
      val params = JsonObject()
      params.addProperty("expression", expression)
      params.addProperty("returnByValue", true)
      params.addProperty("userGesture", true)
      val response = cdp.send("Runtime.evaluate", params)
      if response.has("exceptionDetails") then
        throw RuntimeException(
          s"The page failed to run the Scala.js bridge: ${response.get("exceptionDetails")}"
        )
      gson.fromJson(response.getAsJsonObject("result").get("value"), classOf[Object])

  end ChromiumBridge

  private class EvaluateBridge(page: Page) extends PageBridge:
    override def isReady: Boolean = java
      .lang
      .Boolean
      .TRUE
      .equals(page.evaluate(s"() => !!${JsBridge.controlInterface}"))

    override protected def call(method: String, args: Option[Object]): Object =
      args match
        case Some(a) =>
          page.evaluate(s"a => ${JsBridge.controlInterface}.${method}(a)", a)
        case None =>
          page.evaluate(s"() => ${JsBridge.controlInterface}.${method}()")

end PageBridge
