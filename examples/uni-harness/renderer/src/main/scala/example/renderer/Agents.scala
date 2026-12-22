package example.renderer

import example.api.{AgentKind, SessionInfo, SessionStatus}
import org.scalajs.dom
import wvlet.uni.cli.term.{TerminalConfig, TerminalEmulator}
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.{TerminalView, TerminalViewConfig}
import wvlet.uni.rx.{Cancelable, Rx}
import wvlet.uni.ui.{Badge, ColorScheme, Tooltip}
import wvlet.uni.ui.agent.UiAgent
import wvlet.uni.ui.base.Side

import scala.language.implicitConversions

/** The terminal of one session: its emulator and view, connected to the program's pty. */
class SessionTerminal(
    id: String,
    client: SessionClient,
    onTitle: String => Unit = _ => (),
    onBell: () => Unit = () => ()
):
  private[renderer] val term = TerminalEmulator(TerminalConfig().withScrollbackLines(5000))
  val view                   = TerminalView(term, TerminalViewConfig().withFontSize(12.5))

  /** True once this window started the program, so the terminal has something to show. */
  val opened = Rx.variable(false)

  private var running      = false
  private var currentRun   = 0
  private var mounted      = false
  private var startOnMount = Option.empty[Boolean]

  term.onTitleChange(onTitle)
  term.onBell(onBell)
  term.onData { data =>
    if running then
      client.write(id, data)
  }

  view.onLinkClick(Ui.openLink)
  view.onResize { (cols, rows) =>
    if running then
      client.resize(id, cols, rows)
  }

  // Output still on its way from a run that ended or was replaced is dropped
  def receive(run: Int, data: String): Unit =
    if running && run == currentRun then
      term.write(data)

  /** Start the program at the size of the view, once the view is on the page and measured. */
  def start(resume: Boolean): Unit =
    startOnMount = Some(resume)
    opened := true
    if mounted then
      startNow()

  private[renderer] def onMounted(): Unit =
    mounted = true
    // The view measures itself when it mounts, so wait for that
    dom.window.setTimeout(() => startNow(), 0)

  private[renderer] def onUnmounted(): Unit = mounted = false

  private def startNow(): Unit =
    startOnMount.foreach { resume =>
      startOnMount = None
      // A run that this one replaces leaves the alternate screen and its modes behind
      leaveFullScreen()
      running = true
      currentRun += 1
      client.start(id, term.cols, term.rows, resume, currentRun)
    }
    if mounted then
      view.focus()

  /** True when it was the current run that ended. */
  def exited(run: Int, code: Int): Boolean =
    val current = running && run == currentRun
    if current then
      running = false
      leaveFullScreen()
      note(s"process exited with code ${code}")
    current

  def stopped(): Unit =
    if running then
      running = false
      leaveFullScreen()
      note("stopped")

  private def leaveFullScreen(): Unit  = TerminalPane.leaveFullScreen(term)
  private def note(text: String): Unit = term.write(s"\r\n\u001b[2m[${text}]\u001b[0m\r\n")

end SessionTerminal

/** A mounted [[SessionTerminal]], in the app's light or dark mode. */
class SessionTerminalPane(terminal: SessionTerminal, appTheme: Rx[ColorScheme]) extends RxElement:
  private var themeWatch: Cancelable = Cancelable.empty

  override def onMount(node: Any): Unit =
    themeWatch = TerminalPane.followTheme(terminal.view, appTheme)
    terminal.onMounted()

  override def beforeUnmount: Unit =
    themeWatch.cancel
    terminal.onUnmounted()

  override def render: RxElement = div(
    cls -> "min-h-0 flex-1 overflow-hidden rounded-xl border border-line",
    terminal.view
  )

end SessionTerminalPane

/**
  * The sidebar of the Agents view: a button for each kind of session, then the sessions. It is
  * hidden from [[UiAgent]], as is [[AgentsView]], so an agent that operates the app through the
  * agent bridge can't start, stop, or remove sessions.
  */
class SessionListView(store: Option[SessionStore]) extends RxElement:

  override def render: RxElement =
    store match
      case Some(s) =>
        list(s)
      case None =>
        p(cls -> "px-4 py-6 text-[12px] leading-5 text-faint", AgentsView.desktopOnly)

  private def startButton(store: SessionStore, kind: AgentKind): RxElement =
    // Installed or not; None while the lookup runs
    val found = store.programs.map(_.map(_.exists(p => p.kind == kind && p.installed)))
    button(
      cls ->
        "flex h-9 w-full items-center gap-2 rounded-lg border border-line bg-surface/70 px-3 text-left text-[13px] font-medium transition enabled:hover:border-brand/50 enabled:hover:bg-hover enabled:active:scale-[0.99] disabled:opacity-60",
      disabled -> found.map(!_.contains(true)),
      onclick  -> { () =>
        store.create(kind)
      },
      span(cls -> "text-brand", AgentsView.icon(kind)),
      span(cls -> "flex-1", kind.label),
      span(
        cls -> "text-[11px] font-normal text-faint",
        found.map {
          case None =>
            "Checking…"
          case Some(false) =>
            s"${kind.program.getOrElse("")} not found"
          case Some(true) =>
            ""
        }
      )
    )

  private def folderButton(store: SessionStore): RxElement = button(
    ariaLabel ->
      store.folder.map(_.fold("Choose a working folder")(f => s"Working folder: ${f}. Change it")),
    titleAttr -> store.folder.map(_.getOrElse("")),
    cls       ->
      "mb-3 flex w-full items-center gap-2 rounded-lg border border-line bg-raised px-3 py-1.5 text-left transition hover:border-brand/50 hover:bg-hover",
    span(cls -> "text-muted", Icons.folder),
    Rx.computed(store.folder, store.home)((f, home) => f.map(_ -> home))
      .map {
        case Some((f, home)) =>
          span(
            cls -> "min-w-0 flex-1",
            span(cls -> "block truncate text-[13px] font-semibold", FolderPath.name(f)),
            span(cls -> "block truncate text-[11px] text-faint", FolderPath.brief(f, home, 30))
          )
        case None =>
          span(cls -> "min-w-0 flex-1 text-[13px] text-brand", "Choose a working folder")
      },
    span(cls -> "text-[15px] text-muted", "▾")
  )

  private def list(store: SessionStore): RxElement = div(
    cls -> "flex min-h-0 flex-1 flex-col",
    UiAgent.hidden,
    div(
      cls -> "space-y-1.5 px-3 pb-3",
      Ui.overline("Working folder"),
      FolderPicker(
        store.client,
        store.folder,
        store.pickerOpen,
        folderButton(store),
        store.useFolder
      ),
      Ui.overline("New session"),
      AgentKind.values.toSeq.map(startButton(store, _))
    ),
    div(
      cls -> "min-h-0 flex-1 overflow-y-auto px-2 pb-3",
      p(
        cls    -> "px-3 py-6 text-center text-[12px] text-faint",
        hidden -> store.sessions.map(_.nonEmpty),
        "No sessions yet. Start one in the folder above."
      ),
      each(
        Rx.computed(store.sessions, store.selected, store.attention, store.titles) {
          (all, sel, marked, titles) =>
            all.map(s => SessionRow(s, sel.contains(s.id), marked(s.id), titles.get(s.id)))
        }
      )(_.info.id)(row => item(store, row))
    )
  )

  private def item(store: SessionStore, row: SessionRow): RxElement =
    val s    = row.info
    val look =
      if row.active then
        "bg-raised font-semibold shadow-[0_6px_18px_-12px_rgb(6_17_20/0.5)] ring-1 ring-line"
      else
        "font-medium hover:bg-hover"
    button(
      cls ->
        s"relative flex w-full items-center gap-2.5 rounded-lg px-3 py-2 text-left transition ${look}",
      titleAttr   -> s.session.folder,
      ariaCurrent -> row.active.toString,
      onclick     -> { () =>
        store.select(s.id)
      },
      when(
        row.active,
        span(cls -> "absolute top-2.5 bottom-2.5 left-0 w-[3px] rounded-r-full bg-brand")
      ),
      span(cls -> "text-muted", AgentsView.icon(s.session.kind)),
      span(
        cls -> "min-w-0 flex-1",
        span(cls -> "block truncate text-[13px]", s.session.folderName),
        span(
          cls -> "block truncate text-[11px] font-normal text-faint",
          // Some programs only set the folder's name, which the row already shows
          row
            .title
            .map(_.trim)
            .filter(t => t.nonEmpty && t != s.session.folderName)
            .getOrElse(s.session.kind.label)
        )
      ),
      if row.marked then
        Badge.dot("Needs attention")
      else
        span(
          cls -> s"shrink-0 text-[11px] font-normal ${AgentsView.tone(s)}",
          AgentsView.statusText(s)
        )
    )

  end item

end SessionListView

/** What one row of the session list shows. */
case class SessionRow(info: SessionInfo, active: Boolean, marked: Boolean, title: Option[String])

/** The main area of the Agents view: the selected session's terminal, with its actions above. */
class AgentsView(store: Option[SessionStore], layout: Layout) extends RxElement:
  private var sidebarWatch: Cancelable = Cancelable.empty

  // The folder list hangs from the sidebar, so it closes with it
  override def onMount(node: Any): Unit =
    sidebarWatch = layout
      .sidebarOpen
      .run { open =>
        if !open then
          store.foreach(_.pickerOpen := false)
      }

  override def beforeUnmount: Unit = sidebarWatch.cancel

  override def render: RxElement = main(
    cls -> "relative flex min-w-0 flex-1 flex-col bg-surface",
    UiAgent.hidden,
    store match
      case Some(s) =>
        Seq[DomNode](
          header(s),
          s.error
            .map {
              case Some(message) =>
                AgentsView.problem(message)
              case None =>
                span()
            },
          body(s)
        )
      case None =>
        Seq[DomNode](AgentsView.message("Agents run in the desktop app", AgentsView.desktopOnly))
  )

  private def action(label: String, run: () => Unit): RxElement = button(
    cls ->
      "shrink-0 rounded-md border border-line px-2.5 py-1 text-[12px] font-medium text-fg transition hover:bg-hover active:scale-95",
    onclick -> { () =>
      run()
    },
    label
  )

  private def bridgeState(s: SessionInfo): RxElement =
    if s.session.kind == AgentKind.Shell || !s.isRunning then
      span()
    else
      val (text, hint, tone) =
        if s.bridged then
          ("UI bridge on", "This agent can read and operate this window over MCP", "bg-glow")
        else
          (
            "UI bridge off",
            "Start the app with pnpm dev:agent to let agents operate this window",
            "bg-faint"
          )
      Tooltip(
        hint,
        trigger = span(
          tabindex -> "0",
          cls      ->
            "flex shrink-0 items-center gap-1.5 rounded-full border border-line px-2.5 py-1 text-[11px] text-muted",
          span(cls -> s"size-1.5 rounded-full ${tone}"),
          text
        )
      ).withSide(Side.Bottom)

  private def actions(store: SessionStore, s: SessionInfo): Seq[DomNode] =
    if s.elsewhere then
      Seq.empty
    else
      val run =
        if s.isRunning then
          Seq(
            action("Stop", () => store.stop(s.id)),
            action("Restart", () => store.start(s.id, resume = false))
          )
        else
          Option
            .when(s.session.canResume)(action("Resume", () => store.start(s.id, resume = true)))
            .toSeq :+
            action(
              if s.session.hasRun then
                "Restart"
              else
                "Start"
              ,
              () => store.start(s.id, resume = false)
            )
      run :+ action("Remove", () => store.remove(s.id))

  private def header(store: SessionStore): RxElement = div(
    cls -> "app-drag flex h-14 shrink-0 items-center gap-2 border-b border-line bg-surface/40 px-4",
    layout
      .sidebarOpen
      .map(open =>
        unless(
          open,
          Ui.iconButton("Open sidebar  ⌘B", Icons.panelLeft, () => layout.toggleSidebar())
        )
      ),
    store
      .current
      .map {
        case Some(s) =>
          div(
            cls -> "flex min-w-0 flex-1 items-center gap-2",
            div(
              cls -> "min-w-0 flex-1 px-1",
              h1(
                cls -> "truncate text-[14px] font-semibold tracking-tight",
                s"${s.session.kind.label} · ${s.session.folderName}"
              ),
              div(cls -> "truncate text-[11px] text-faint", s.session.folder)
            ),
            bridgeState(s),
            actions(store, s)
          )
        case None =>
          h1(cls -> "flex-1 px-1 text-[14px] font-semibold tracking-tight", "Agents")
      },
    layout
      .dockOpen
      .map(open =>
        unless(
          open,
          Ui.iconButton("Open dock  ⌘⇧B", Icons.panelRight, () => layout.toggleDock(), Side.Left)
        )
      )
  )

  // Follows what the body depends on, so a status change doesn't mount the terminal again
  private def body(store: SessionStore): RxElement = div(
    cls -> "flex min-h-0 flex-1 flex-col",
    Rx.computed(store.current)(_.flatMap(s => s.error.map(e => (s.id, e))))
      .map {
        case Some((id, message)) =>
          AgentsView.problem(
            message,
            FolderPicker(
              store.client,
              store.folder,
              Rx.variable(false),
              action("Choose Folder", () => ()),
              folder => store.move(id, folder)
            )
          )
        case None =>
          span()
      },
    Rx.computed(store.current)(_.map(s => (s.id, s.elsewhere)))
      .map {
        case None =>
          AgentsView.message(
            "No session selected",
            "Choose a working folder in the sidebar, then start Claude Code, Codex, or a shell there."
          )
        case Some((_, true)) =>
          AgentsView.message(
            "Running in another window",
            "Use the window that started this session, or stop it there first."
          )
        case Some((id, false)) =>
          val terminal = store.terminal(id)
          div(
            cls -> "flex min-h-0 flex-1 flex-col p-3",
            terminal
              .opened
              .map { opened =>
                if opened then
                  SessionTerminalPane(terminal, layout.theme)
                else
                  AgentsView.message(
                    "This session is stopped",
                    AgentsView.stoppedHint(store.sessions.get.find(_.id == id).map(_.session.kind))
                  )
              }
          )
      }
  )

end AgentsView

object AgentsView:
  val desktopOnly =
    "The browser app can't run programs on your computer. " +
      "Run pnpm dev to open the desktop app."

  def stoppedHint(kind: Option[AgentKind]): String =
    kind match
      case Some(AgentKind.ClaudeCode) =>
        "Resume continues its conversation. Restart begins a new one in the same folder."
      case Some(AgentKind.Codex) =>
        "Resume lists your earlier conversations. Restart begins a new one in the same folder."
      case _ =>
        "Restart opens a new shell in the same folder."

  def icon(kind: AgentKind): RxElement =
    kind match
      case AgentKind.ClaudeCode =>
        Icons.sparkle
      case AgentKind.Codex =>
        Icons.code
      case AgentKind.Shell =>
        Icons.terminal

  def statusText(s: SessionInfo): String =
    s.status match
      case SessionStatus.Running if s.elsewhere =>
        "Other window"
      case SessionStatus.Running =>
        "Running"
      case SessionStatus.Exited =>
        s"Exited (${s.exitCode.getOrElse(0)})"
      case SessionStatus.Stopped if s.error.isDefined =>
        "Failed"
      case SessionStatus.Stopped =>
        "Stopped"

  def tone(s: SessionInfo): String =
    if s.isRunning then
      "text-brand"
    else if s.error.isDefined || s.exitCode.exists(_ != 0) then
      "text-red-500"
    else
      "text-faint"

  private def message(title: String, detail: String): RxElement = div(
    cls -> "grid min-h-0 flex-1 place-items-center p-8 text-center",
    div(
      cls -> "max-w-sm",
      div(cls -> "text-[15px] font-semibold", title),
      p(cls   -> "mt-1.5 text-[13px] leading-5 text-muted", detail)
    )
  )

  private def problem(text: String, actions: RxElement*): RxElement = div(
    role -> "alert",
    cls  ->
      "mx-3 mt-3 flex items-center gap-3 rounded-lg border border-red-500/30 bg-red-500/10 px-4 py-2 text-[12px] text-red-500",
    span(cls -> "min-w-0 flex-1", text),
    actions
  )

end AgentsView
