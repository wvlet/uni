package example.server

import example.api.{AgentKind, SessionStatus}
import wvlet.uni.cli.term.{PtyOptions, PtyProcess}
import wvlet.uni.test.UniTest
import wvlet.uni.util.settings.InMemoryStoreBackend

import scala.collection.mutable

/** An in-memory program: tests write its output and end it. */
class FakePty(val launch: Launch, val bridge: Option[BridgeAccess], val options: PtyOptions)
    extends PtyProcess:
  val input                                           = mutable.Buffer.empty[String]
  var killed                                          = false
  private var dataListener: String => Unit            = _ => ()
  private var exitListener: Int => Unit               = _ => ()
  def print(data: String): Unit                       = dataListener(data)
  def exit(code: Int): Unit                           = exitListener(code)
  override def write(data: String): Unit              = input += data
  override def resize(cols: Int, rows: Int): Unit     = ()
  override def onData(listener: String => Unit): Unit = dataListener = listener
  override def onExit(listener: Int => Unit): Unit    = exitListener = listener
  override def kill(): Unit                           = killed = true

class FakeHost extends SessionHost:
  val ptys      = mutable.Buffer.empty[FakePty]
  val output    = mutable.Buffer.empty[(Int, String, String)]
  val exits     = mutable.Buffer.empty[(String, Int)]
  val revoked   = mutable.Buffer.empty[String]
  var folders   = Set("/work/uni", "/work/other")
  private var n = 0

  override def spawn(
      kind: AgentKind,
      launch: Launch,
      bridge: Option[BridgeAccess],
      options: PtyOptions
  ): PtyProcess =
    val p = FakePty(launch, bridge, options)
    ptys += p
    p

  override def kill(pty: PtyProcess): Unit     = pty.kill()
  override def isFolder(path: String): Boolean = folders(path)
  override def newConversationId(): String     =
    n += 1
    s"conversation-${n}"

  override def now(): Long                                    = 1000L
  override def grantBridge(window: Int): Option[BridgeAccess] = Some(
    BridgeAccess("http://bridge", s"token-${ptys.size + 1}")
  )

  override def revokeBridge(access: BridgeAccess): Unit = revoked += access.token
  override def onData(window: Int, id: String, run: Int, data: String): Unit =
    output += ((window, id, data))

  override def onExit(window: Int, id: String, run: Int, code: Int): Unit = exits += (id -> code)
  override def onChanged(): Unit                                          = ()

end FakeHost

class AgentSessionsTest extends UniTest:
  private val window1 = 1
  private val window2 = 2

  private class Fixture:
    val host             = FakeHost()
    val backend          = InMemoryStoreBackend()
    val sessions         = AgentSessions(backend, host)
    def info(id: String) = sessions.list(window1).find(_.id == id).get
    def started(kind: AgentKind = AgentKind.ClaudeCode): String =
      val id = sessions.create(kind, "/work/uni").id
      sessions.start(window1, id, 100, 30, resume = false)
      id

  test("run several sessions at once, each with its own output and input") {
    val f      = Fixture()
    val (a, b) = (f.started(), f.started(AgentKind.Codex))
    f.host.ptys.map(p => (p.options.cwd, p.options.cols)).toSeq shouldBe
      Seq((Some("/work/uni"), 100), (Some("/work/uni"), 100))
    f.host.ptys(0).print("from a")
    f.host.ptys(1).print("from b")
    f.host.output.toSeq shouldBe Seq((window1, a, "from a"), (window1, b, "from b"))
    f.sessions.write(window1, b, "hi")
    f.host.ptys(0).input.toSeq shouldBe Seq.empty
    f.host.ptys(1).input.toSeq shouldBe Seq("hi")
  }

  test("only the window that started a session can write to, stop, restart, or remove it") {
    val f  = Fixture()
    val id = f.started()
    f.sessions.write(window2, id, "rm -rf")
    f.sessions.stop(window2, id)
    f.sessions.start(window2, id, 80, 24, resume = false)
    f.sessions.remove(window2, id)
    f.sessions.moveTo(window2, id, "/work/other")
    f.host.ptys.size shouldBe 1
    f.host.ptys(0).input.toSeq shouldBe Seq.empty
    f.host.ptys(0).killed shouldBe false
    f.info(id).status shouldBe SessionStatus.Running
    f.sessions.list(window2).map(_.elsewhere) shouldBe Seq(true)
  }

  test("a window that goes away stops its own sessions, which another window can then start") {
    val f     = Fixture()
    val mine  = f.started()
    val other = f.sessions.create(AgentKind.Codex, "/work/other").id
    f.sessions.start(window2, other, 80, 24, resume = false)
    f.sessions.windowGone(window1)
    f.host.ptys.map(_.killed).toSeq shouldBe Seq(true, false)
    f.sessions.runningIn(window1).isEmpty shouldBe true
    f.sessions.start(window2, mine, 80, 24, resume = true)
    f.info(mine).elsewhere shouldBe true
  }

  test("resume continues the Claude Code conversation, and restart begins another") {
    val f  = Fixture()
    val id = f.started()
    f.host.ptys(0).launch shouldBe Launch.Fresh("conversation-1")
    f.host.ptys(0).exit(0)
    // The saved list is enough after an app restart
    val again = AgentSessions(f.backend, f.host)
    again.list(window1).map(_.status) shouldBe Seq(SessionStatus.Stopped)
    again.start(window1, id, 80, 24, resume = true)
    f.host.ptys(1).launch shouldBe Launch.Resume(Some("conversation-1"))
    again.start(window1, id, 80, 24, resume = false)
    f.host.ptys(1).killed shouldBe true
    f.host.ptys(2).launch shouldBe Launch.Fresh("conversation-2")
  }

  test("output and the exit of a replaced run don't reach the new one") {
    val f  = Fixture()
    val id = f.started()
    f.sessions.start(window1, id, 80, 24, resume = false)
    f.host.ptys(0).print("late")
    f.host.ptys(0).exit(1)
    f.host.output.isEmpty shouldBe true
    f.host.exits.isEmpty shouldBe true
    f.info(id).status shouldBe SessionStatus.Running
  }

  test("a bridge token is revoked however the session ends, and a shell gets none") {
    val f               = Fixture()
    val Seq(a, b, c, d) = Seq.fill(4)(f.started()): @unchecked
    f.host.ptys(0).exit(3)
    f.sessions.stop(window1, b)
    f.sessions.remove(window1, c)
    f.sessions.windowGone(window1)
    f.host.revoked.toSeq shouldBe Seq("token-1", "token-2", "token-3", "token-4")
    f.info(a).exitCode shouldBe Some(3)
    f.info(d).status shouldBe SessionStatus.Stopped
    f.started(AgentKind.Shell)
    f.host.ptys.last.bridge shouldBe None
  }

  test("a missing folder keeps the session with an error, and another folder starts afresh") {
    val f  = Fixture()
    val id = f.started()
    f.host.ptys(0).exit(0)
    f.host.folders = Set("/work/other")
    f.sessions.start(window1, id, 80, 24, resume = true)
    f.host.ptys.size shouldBe 1
    f.info(id).error.getOrElse("") shouldContain "/work/uni"
    f.sessions.moveTo(window1, id, "/work/other")
    f.info(id).error shouldBe None
    f.info(id).session.canResume shouldBe false
    f.sessions.recentFolders shouldBe Seq("/work/other")
  }

  test("recent folders come latest first, without repeats or folders that are gone") {
    val f = Fixture()
    f.sessions.create(AgentKind.Shell, "/work/uni")
    f.sessions.useFolder("/work/other") shouldBe true
    f.sessions.useFolder("/work/none") shouldBe false
    f.sessions.recentFolders shouldBe Seq("/work/other", "/work/uni")
    f.sessions.useFolder("/work/uni")
    f.sessions.recentFolders shouldBe Seq("/work/uni", "/work/other")
    AgentSessions(f.backend, f.host).recentFolders shouldBe Seq("/work/uni", "/work/other")
    f.host.folders = Set("/work/other")
    f.sessions.recentFolders shouldBe Seq("/work/other")
  }

end AgentSessionsTest
