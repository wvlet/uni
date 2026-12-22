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
package example.server

import wvlet.uni.ui.agent.UiAgentApi
import wvlet.uni.electron.ElectronRenderer
import wvlet.uni.electron.testing.ElectronTestbed
import wvlet.uni.http.{HttpMethod, HttpStatus, Request}
import wvlet.uni.http.rpc.RPCRouter
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

/** A renderer-side `UiAgentApi` with one fixed screen, standing in for uni-ui's `UiAgent`. */
class FixedScreen(name: String = "send") extends UiAgentApi:
  override def snapshot(): Rx[String] = Rx.single(s"""[{"ref":"button:${name}","kind":"button"}]""")
  override def query(kind: Option[String], text: Option[String], ref: Option[String]): Rx[String] =
    Rx.single(s"""{"kind":"${kind.getOrElse("")}"}""")

  override def act(ref: String, action: String, value: Option[String]): Rx[String] = Rx.single(
    s"""{"status":"applied","ref":"${ref}","action":"${action}"}"""
  )

  override def changes(since: Long): Rx[String] = Rx.single(s"""{"changes":[],"cursor":${since}}""")

class AgentBridgeTest extends UniTest:

  private val token = AgentBridge.newToken()

  /** A window whose renderer serves [[FixedScreen]] over the reverse IPC channel. */
  private def window(id: Int, name: String, focused: Boolean = false) =
    val testbed = ElectronTestbed()
    ElectronRenderer.serve(testbed.bridge(), RPCRouter.of[UiAgentApi](FixedScreen(name)))
    AgentBridge.AgentWindow(id, testbed.newMainClient(), () => s"Window ${id}", () => focused)

  private def windows(ws: AgentBridge.AgentWindow*) =
    val opened = AgentBridge.AgentWindows()
    ws.foreach(opened.add)
    opened

  /** The bridge, forwarding to the given windows. */
  private def bridge(opened: AgentBridge.AgentWindows = windows(window(1, "send"))) = AgentBridge
    .handler(AgentBridge.Forwarder(opened), token)

  private def callTool(name: String, arguments: String) =
    s"""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"${name}",""" +
      s""""arguments":${arguments}}}"""

  private def bodyOf(opened: AgentBridge.AgentWindows, name: String, arguments: String = "{}") =
    bridge(opened)
      .handle(post(callTool(name, arguments), Some(s"Bearer ${token}")))
      .map(_.contentAsString.getOrElse(""))

  private def post(body: String, auth: Option[String]): Request =
    val r = Request(HttpMethod.POST, AgentBridge.Path).withJsonContent(body)
    auth.fold(r)(a => r.addHeader("Authorization", a))

  private val toolsList = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""

  test("newToken makes 32 random bytes as hex") {
    token shouldMatch {
      case t: String if t.matches("[0-9a-f]{64}") =>
    }
    AgentBridge.newToken() shouldNotBe token
  }

  test("list the bridge tools for a request with the token") {
    bridge()
      .handle(post(toolsList, Some(s"Bearer ${token}")))
      .map { r =>
        r.status shouldBe HttpStatus.Ok_200
        val body = r.contentAsString.getOrElse("")
        Seq("windows", "snapshot", "query", "act", "changes").foreach { name =>
          body shouldContain s""""name":"${name}""""
        }
      }
  }

  test("accept the Bearer scheme in any case") {
    bridge()
      .handle(post(toolsList, Some(s"bearer ${token}")))
      .map { r =>
        r.status shouldBe HttpStatus.Ok_200
      }
  }

  test("reject a request without a token") {
    bridge()
      .handle(post(toolsList, None))
      .map { r =>
        r.status shouldBe HttpStatus.Unauthorized_401
        r.contentAsString.getOrElse("") shouldNotContain "snapshot"
      }
  }

  test("reject a request with a wrong token") {
    val wrong = AgentBridge.newToken()
    Rx.zip(
        bridge().handle(post(toolsList, Some(s"Bearer ${wrong}"))),
        bridge().handle(post(toolsList, Some(token))),
        bridge().handle(post(toolsList, Some(s"Bearer ${token}x")))
      )
      .map { (a, b, c) =>
        a.status shouldBe HttpStatus.Unauthorized_401
        b.status shouldBe HttpStatus.Unauthorized_401
        c.status shouldBe HttpStatus.Unauthorized_401
      }
  }

  test("answer only on the MCP path") {
    bridge()
      .handle(
        Request(HttpMethod.POST, "/other")
          .withJsonContent(toolsList)
          .addHeader("Authorization", s"Bearer ${token}")
      )
      .map { r =>
        r.status shouldBe HttpStatus.NotFound_404
      }
  }

  test("a tool call reaches the renderer over the reverse IPC channel") {
    val call =
      """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"act",""" +
        """"arguments":{"ref":"button:send","action":"press"}}}"""
    bridge()
      .handle(post(call, Some(s"Bearer ${token}")))
      .map { r =>
        r.status shouldBe HttpStatus.Ok_200
        val body = r.contentAsString.getOrElse("")
        body shouldContain "applied"
        body shouldContain "button:send"
        body shouldContain "\"isError\":false"
      }
  }

  test("windows lists the open windows and marks the default") {
    bodyOf(windows(window(1, "a"), window(2, "b", focused = true), window(3, "c")), "windows").map {
      body =>
        body shouldContain """\"id\":1"""
        body shouldContain """\"title\":\"Window 2\""""
        body shouldContain """\"id\":2,\"title\":\"Window 2\",\"focused\":true,\"default\":true"""
        body shouldContain """\"id\":3,\"title\":\"Window 3\",\"focused\":false,\"default\":false"""
    }
  }

  test("a call without a window id goes to the focused window") {
    bodyOf(windows(window(1, "a", focused = true), window(2, "b")), "snapshot").map { body =>
      body shouldContain "button:a"
      body shouldContain """\"window\":1"""
    }
  }

  test("a call without a window id goes to the newest window when none is focused") {
    bodyOf(windows(window(1, "a"), window(2, "b")), "snapshot").map { body =>
      body shouldContain "button:b"
      body shouldContain """\"window\":2"""
    }
  }

  test("a call with a window id goes to that window") {
    bodyOf(windows(window(1, "a"), window(2, "b", focused = true)), "snapshot", """{"window":1}""")
      .map { body =>
        body shouldContain "button:a"
        body shouldNotContain "button:b"
      }
  }

  test("an unknown window id is an error that points to windows") {
    bodyOf(windows(window(1, "a")), "snapshot", """{"window":9}""").map { body =>
      body shouldContain "\"isError\":true"
      body shouldContain "call windows"
    }
  }

  test("a closed window is no longer listed or targeted") {
    val opened = windows(window(1, "a"), window(2, "b"))
    opened.remove(2)
    Rx.zip(
        bodyOf(opened, "windows"),
        bodyOf(opened, "snapshot", """{"window":2}"""),
        bodyOf(opened, "snapshot")
      )
      .map { (list, closed, default) =>
        list shouldNotContain """\"id\":2"""
        closed shouldContain "\"isError\":true"
        default shouldContain "button:a"
      }
  }

  test("with no window open, a call fails") {
    bodyOf(windows(), "snapshot").map { body =>
      body shouldContain "\"isError\":true"
      body shouldContain "No window is open"
    }
  }

  test("a session's token reaches its own window, and stops working once revoked") {
    // The user is in window 2 while the session of window 1 calls
    val opened = windows(window(1, "mine"), window(2, "theirs", focused = true))
    val tokens = AgentBridge.Tokens()
    tokens.add("user", AgentBridge.Forwarder(opened))
    tokens.add("session", AgentBridge.Forwarder(opened, home = Some(1)))
    def call(token: String) = AgentBridge
      .handler(tokens)
      .handle(post(callTool("snapshot", "{}"), Some(s"Bearer ${token}")))
    Rx.zip(call("user"), call("session"))
      .flatMap { (user, session) =>
        user.contentAsString.getOrElse("") shouldContain "theirs"
        session.contentAsString.getOrElse("") shouldContain "mine"
        tokens.revoke("session")
        Rx.zip(call("session"), call("user"))
      }
      .map { (session, user) =>
        session.status shouldBe HttpStatus.Unauthorized_401
        user.status shouldBe HttpStatus.Ok_200
      }
  }

end AgentBridgeTest
