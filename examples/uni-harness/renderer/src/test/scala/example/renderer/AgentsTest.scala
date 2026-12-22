package example.renderer

import example.api.*
import org.scalajs.dom
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx
import wvlet.uni.ui.ColorScheme
import wvlet.uni.ui.agent.UiAgent

import scala.collection.mutable
import scala.concurrent.Future

/** Sessions held in the page, standing in for the main process. */
class PageSessions(installed: Set[AgentKind]) extends SessionClient:
  var sessions                                    = Seq.empty[SessionInfo]
  val calls                                       = mutable.Buffer.empty[String]
  private var data: (String, Int, String) => Unit = (_, _, _) => ()
  private var exit: (String, Int, Int) => Unit    = (_, _, _) => ()
  private var changed: () => Unit                 = () => ()

  private var runs = Map.empty[String, Int]

  def print(id: String, text: String): Unit = printFrom(runs(id), id, text)

  /** Output or an exit that arrives late, from an earlier run. */
  def printFrom(run: Int, id: String, text: String): Unit = data(id, run, text)
  def endRun(run: Int, id: String, code: Int): Unit       = exit(id, run, code)
  def end(id: String, code: Int): Unit                    =
    set(id)(_.copy(status = SessionStatus.Exited, exitCode = Some(code)))
    exit(id, runs(id), code)

  def set(id: String)(f: SessionInfo => SessionInfo): Unit =
    sessions = sessions.map(s =>
      if s.id == id then
        f(s)
      else
        s
    )
    changed()

  override def programs(): Future[Seq[AgentProgram]] = Future.successful(
    AgentKind.values.toSeq.map(k => AgentProgram(k, installed(k)))
  )

  override def list(): Future[Seq[SessionInfo]]                = Future.successful(sessions)
  override def create(kind: AgentKind): Future[Option[String]] =
    val id = s"s-${sessions.size + 1}"
    sessions =
      SessionInfo(AgentSession(id, kind, s"/work/${id}", 0), SessionStatus.Stopped) +: sessions
    Future.successful(Some(id))

  override def move(id: String): Future[Boolean]   = Future.successful(true)
  override def remove(id: String): Future[Boolean] =
    sessions = sessions.filterNot(_.id == id)
    changed()
    Future.successful(true)

  override def start(id: String, cols: Int, rows: Int, resume: Boolean, run: Int): Unit =
    runs += id -> run
    calls += s"start ${id} resume=${resume}"
    set(id)(s =>
      s.copy(
        status = SessionStatus.Running,
        exitCode = None,
        session = s.session.copy(hasRun = true)
      )
    )

  override def stop(id: String): Unit                         = calls += s"stop ${id}"
  override def write(id: String, data: String): Unit          = calls += s"write ${id} ${data}"
  override def resize(id: String, cols: Int, rows: Int): Unit = ()
  override def onData(f: (String, Int, String) => Unit): Unit = data = f
  override def onExit(f: (String, Int, Int) => Unit): Unit    = exit = f
  override def onChanged(f: () => Unit): Unit                 = changed = f

end PageSessions

class AgentsTest extends DomTestSupport:
  import scala.concurrent.ExecutionContext.Implicits.global

  private def shell(client: Option[SessionClient]): (Mounted, Layout) =
    val layout = Layout.inMemory()
    layout.dockOpen := false
    layout.showView(View.Agents)
    val store = ChatStore(example.server.ChatService(respond = p => Rx.single(p)))
    (mount(Shell(layout, store, RpcLog(), Transport.ElectronIPC, client)), layout)

  private def buttonNamed(m: Mounted, text: String): dom.html.Button = m
    .query
    .queryAll("button")
    .find(_.textContent.startsWith(text))
    .getOrElse(fail(s"No button ${text}"))
    .asInstanceOf[dom.html.Button]

  private def has(m: Mounted, text: String): Boolean = m
    .query
    .queryAll("button")
    .exists(_.textContent.startsWith(text))

  // Mounting, the client's futures, and the start after the view is measured each take a step
  private def steps(n: Int = 6): Rx[Unit] =
    if n == 0 then
      Rx.single(())
    else
      settle().flatMap(_ => steps(n - 1))

  test("a new session starts in a terminal, and Resume appears after it exits") {
    val client = PageSessions(Set(AgentKind.ClaudeCode, AgentKind.Codex, AgentKind.Shell))
    val (m, _) = shell(Some(client))
    steps()
      .flatMap { _ =>
        fireEvent.click(buttonNamed(m, "Codex"))
        steps()
      }
      .flatMap { _ =>
        client.calls.toSeq shouldBe Seq("start s-1 resume=false")
        has(m, "Stop") shouldBe true
        has(m, "Resume") shouldBe false
        client.end("s-1", 2)
        steps()
      }
      .map { _ =>
        m.query.queryAll("button").exists(_.textContent.contains("Exited (2)")) shouldBe true
        fireEvent.click(buttonNamed(m, "Resume"))
      }
      .flatMap(_ => steps())
      .map(_ => client.calls.last shouldBe "start s-1 resume=true")
  }

  test("a program that isn't installed can't be started") {
    val (m, _) = shell(Some(PageSessions(Set(AgentKind.ClaudeCode, AgentKind.Shell))))
    steps().map { _ =>
      buttonNamed(m, "Claude Code").disabled shouldBe false
      buttonNamed(m, "Codex").disabled shouldBe true
      buttonNamed(m, "Codex").textContent shouldContain "codex not found"
    }
  }

  test("what is left of a replaced run doesn't touch the new one, and an exit clears the title") {
    val client = PageSessions(AgentKind.values.toSet)
    val store  = SessionStore(client)
    Rx.future(store.load().flatMap(_ => store.create(AgentKind.Codex)))
      .flatMap { _ =>
        mount(SessionTerminalPane(store.terminal("s-1"), Rx.variable(ColorScheme.Light)))
        steps()
      }
      .flatMap { _ =>
        // Replaced in the middle of a synchronized full-screen frame
        client.print("s-1", "\u001b[?1049h\u001b[?2026hold")
        store.start("s-1", resume = false)
        steps()
      }
      .map { _ =>
        val term = store.terminal("s-1").term
        term.isSynchronizedOutput shouldBe false
        client.printFrom(1, "s-1", "late")
        client.endRun(1, "s-1", 0)
        client.print("s-1", "\u001b]2;Topic\u0007new")
        term.screen.text shouldContain "new"
        term.screen.text shouldNotContain "late"
        term.screen.text shouldNotContain "exited"
        store.titles.get shouldBe Map("s-1" -> "Topic")
        client.end("s-1", 1)
        store.titles.get shouldBe Map.empty
      }
  }

  test("a bell marks a session that is out of view, until it is shown") {
    val client                                      = PageSessions(AgentKind.values.toSet)
    val store                                       = SessionStore(client)
    def open(kind: AgentKind, id: String): Rx[Unit] = Rx
      .future(store.create(kind))
      .flatMap { _ =>
        mount(SessionTerminalPane(store.terminal(id), Rx.variable(ColorScheme.Light)))
        steps()
      }
    open(AgentKind.Codex, "s-1")
      .flatMap(_ => open(AgentKind.ClaudeCode, "s-2"))
      .flatMap { _ =>
        client.print("s-2", "\u0007")
        store.attention.get shouldBe Set.empty
        client.print("s-1", "\u0007")
        store.attention.get shouldBe Set("s-1")
        // Removing the selected session brings the marked one into view
        Rx.future(store.remove("s-2"))
      }
      .flatMap(_ => steps())
      .map { _ =>
        store.selected.get shouldBe Some("s-1")
        store.attention.get shouldBe Set.empty
      }
  }

  test("Ctrl+B goes to a focused terminal only, and ⌘B still folds the sidebar") {
    val client      = PageSessions(AgentKind.values.toSet)
    val (m, layout) = shell(Some(client))
    steps()
      .flatMap { _ =>
        fireEvent.click(buttonNamed(m, "Shell"))
        steps()
      }
      .map { _ =>
        val input = m.get(".uni-term-input").asInstanceOf[dom.html.Element]
        input.focus()
        fireEvent.keyDown(input, "b", ctrlKey = true)
        client.calls.last shouldBe "write s-1 \u0002"
        layout.sidebarOpen.get shouldBe true
        fireEvent.keyDown(input, "b", metaKey = true)
        layout.sidebarOpen.get shouldBe false
        input.blur()
        fireEvent.keyDown(dom.document.body, "b", ctrlKey = true)
        layout.sidebarOpen.get shouldBe true
      }
  }

  test("an agent operating the page sees no session, action, or terminal text") {
    val client = PageSessions(AgentKind.values.toSet)
    val (m, _) = shell(Some(client))
    steps()
      .flatMap { _ =>
        fireEvent.click(buttonNamed(m, "Claude Code"))
        steps()
      }
      .flatMap { _ =>
        client.print("s-1", "top secret output")
        val agent = UiAgent.install()
        agent
          .api
          .snapshot()
          .map { json =>
            agent.uninstall()
            Seq("s-1", "Stop", "Remove", "Claude Code", "UI bridge", "top secret").foreach { text =>
              json shouldNotContain text
            }
          }
      }
  }

  test("a half-written prompt survives a visit to the Agents view") {
    val (m, layout) = shell(Some(PageSessions(Set.empty)))
    layout.showView(View.Chats)
    steps().flatMap { _ =>
      val box = m.get("textarea").asInstanceOf[dom.html.TextArea]
      fireEvent.input(box, "half a thought")
      layout.showView(View.Agents)
      steps().map { _ =>
        layout.showView(View.Chats)
        m.get("textarea").asInstanceOf[dom.html.TextArea].value shouldBe "half a thought"
      }
    }
  }

  test("the chat and the Agents view each remember their dock") {
    val layout = Layout.inMemory()
    layout.showView(View.Agents)
    layout.dockOpen.get shouldBe false
    layout.toggleDock()
    layout.showView(View.Chats)
    layout.toggleDock()
    layout.showView(View.Agents)
    layout.dockOpen.get shouldBe true
    layout.showView(View.Files)
    layout.dockOpen.get shouldBe true
    layout.showView(View.Chats)
    layout.dockOpen.get shouldBe false
  }

  test("a program that ends on the normal screen leaves its output and cursor in place") {
    val term = wvlet.uni.cli.term.TerminalEmulator()
    term.write("one\r\ntwo\r\nthree")
    TerminalPane.leaveFullScreen(term)
    term.write("\r\nend")
    term.screen.text shouldBe "one\ntwo\nthree\nend"
  }

  test("each window keeps its own view, and a new window starts from the last one") {
    val prefix = "uni-harness-test-windows."
    val first  = Layout.persistent(prefix)
    val second = Layout.persistent(prefix)
    first.showView(View.Agents)
    // What the browser sends to the other windows of the app
    val key   = s"${prefix}mainView"
    val event =
      scala
        .scalajs
        .js
        .Dynamic
        .newInstance(scala.scalajs.js.Dynamic.global.StorageEvent)(
          "storage",
          scala
            .scalajs
            .js
            .Dynamic
            .literal(
              key = key,
              newValue = dom.window.localStorage.getItem(key),
              storageArea = dom.window.localStorage
            )
        )
    dom.window.dispatchEvent(event.asInstanceOf[dom.Event])
    second.mainView.get shouldBe View.Chats
    Layout.persistent(prefix).mainView.get shouldBe View.Agents
  }

  test("the browser app explains that agents need the desktop app") {
    val (m, _) = shell(None)
    steps().map(_ => m.get("main.bg-surface").textContent shouldContain "desktop app")
  }

end AgentsTest
