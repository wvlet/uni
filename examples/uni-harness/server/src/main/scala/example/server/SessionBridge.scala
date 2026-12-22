package example.server

import example.api.{AgentKind, ProgramList, SessionList}
import wvlet.uni.cli.term.{NodePty, PtyOptions, PtyProcess}
import wvlet.uni.electron.ElectronRPCServerConfig
import wvlet.uni.log.LogSupport
import wvlet.uni.weaver.Weaver

import scala.collection.mutable
import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.annotation.JSExportTopLevel

/**
  * Serves [[AgentSessions]] to the renderer's Agents view, through the preload script's
  * `uniSessions` bridge.
  *
  * The main process shows the folder picker and the confirmations as native dialogs. So a page
  * never supplies a path or a command, and an agent that operates the page can't answer them.
  */
object SessionBridge extends LogSupport:
  private val senderCheck                   = ElectronRPCServerConfig()
  private val windows                       = mutable.HashMap.empty[Int, js.Dynamic]
  private var active: Option[AgentSessions] = None

  private def send(window: Int, channel: String, args: js.Any*): Unit = windows
    .get(window)
    .filterNot(_.isDestroyed().asInstanceOf[Boolean])
    .foreach(_.applyDynamic("send")((channel: js.Any) +: args*))

  private class ElectronHost(nodePty: js.Dynamic) extends SessionHost:
    override def spawn(
        kind: AgentKind,
        launch: Launch,
        bridge: Option[BridgeAccess],
        options: PtyOptions
    ): PtyProcess =
      val c = AgentCommand.forSession(
        kind,
        launch,
        bridge,
        HostShell.defaultShell,
        HostShell.isWindows
      )
      val (args, opts) =
        if kind == AgentKind.Shell then
          ShellIntegration.wrap(c.file, c.args, options)
        else
          (c.args, options.withEnv(c.env))
      NodePty.spawn(nodePty, c.file, args, opts)

    override def kill(pty: PtyProcess): Unit     = HostShell.killTree(pty)
    override def isFolder(path: String): Boolean = HostShell.isFolder(path)
    override def newConversationId(): String     = js.Dynamic.global.crypto.randomUUID().toString
    override def now(): Long                     = js.Date.now().toLong
    override def grantBridge(window: Int): Option[BridgeAccess] = AgentBridge.grant(window)
    override def revokeBridge(access: BridgeAccess): Unit       = AgentBridge.revoke(access)
    override def onData(window: Int, id: String, run: Int, data: String): Unit = send(
      window,
      "session-data",
      id,
      run,
      data
    )

    override def onExit(window: Int, id: String, run: Int, code: Int): Unit = send(
      window,
      "session-exit",
      id,
      run,
      code
    )

    override def onChanged(): Unit = windows.keys.foreach(send(_, "session-changed"))

  end ElectronHost

  /** `electron` is the module's `{ ipcMain, dialog, BrowserWindow }`. */
  @JSExportTopLevel("wireSessions")
  def wireSessions(electron: js.Dynamic, nodePty: js.Dynamic, dataDir: String): Unit =
    val ipcMain  = electron.ipcMain
    val dialogs  = NativeDialogs(electron)
    val sessions = AgentSessions(ChatService.inDirectory(dataDir), ElectronHost(nodePty))
    active = Some(sessions)

    handle(ipcMain, "session-programs") { (_, _) =>
      HostShell.programs().map(ps => Weaver.toJson(ProgramList(ps)): js.Any).toJSPromise
    }
    handle(ipcMain, "session-list") { (sender, _) =>
      Weaver.toJson(SessionList(sessions.list(watch(sender, sessions))))
    }
    // Resolves to the new session's id, or null when the user cancels the picker
    handle(ipcMain, "session-create") { (sender, args) =>
      AgentKind.values.find(k => (args(0): Any) == k.toString) match
        case Some(kind) =>
          dialogs
            .pickFolder(
              sender,
              s"Choose a folder for ${kind.label}",
              sessions.lastFolder.filter(HostShell.isFolder).orElse(HostShell.homeDir)
            )
            .map(_.map(sessions.create(kind, _).id).orNull: js.Any)
            .toJSPromise
        case None =>
          null
    }
    handle(ipcMain, "session-move") { (sender, args) =>
      withId(args) { id =>
        dialogs
          .pickFolder(
            sender,
            "Choose another folder",
            sessions.lastFolder.orElse(HostShell.homeDir)
          )
          .map { folder =>
            folder.foreach(sessions.moveTo(windowOf(sender), id, _))
            folder.isDefined: js.Any
          }
          .toJSPromise
      }
    }
    // Resolves to true when the session was removed
    handle(ipcMain, "session-remove") { (sender, args) =>
      withId(args) { id =>
        val window = windowOf(sender)
        sessions.runningIn(window).find(_.id == id) match
          case Some(s) =>
            dialogs
              .confirm(
                sender,
                s"Stop and remove this ${s.kind.label} session?",
                s"It is still running in ${s.folder}.",
                "Stop and Remove"
              )
              .map { ok =>
                if ok then
                  sessions.remove(window, id)
                ok: js.Any
              }
              .toJSPromise
          case None =>
            sessions.remove(window, id)
            true
      }
    }
    on(ipcMain, "session-start") { (sender, args) =>
      withId(args) { id =>
        sessions.start(
          watch(sender, sessions),
          id,
          size(args(1), 80),
          size(args(2), 24),
          resume = (args(3): Any) == true,
          runNumber = runNumber(args(4))
        )
      }
    }
    on(ipcMain, "session-stop") { (sender, args) =>
      withId(args)(id => sessions.stop(windowOf(sender), id))
    }
    on(ipcMain, "session-input") { (sender, args) =>
      if js.typeOf(args(1)) == "string" then
        withId(args)(id => sessions.write(windowOf(sender), id, args(1).toString))
    }
    on(ipcMain, "session-resize") { (sender, args) =>
      withId(args)(id =>
        sessions.resize(windowOf(sender), id, size(args(1), 80), size(args(2), 24))
      )
    }

  end wireSessions

  /** The running sessions of a window (its `webContents.id`), to ask before closing it. */
  @JSExportTopLevel("runningSessions")
  def runningSessions(webContentsId: Int): Int = active.fold(0)(_.runningIn(webContentsId).size)

  private def windowOf(sender: js.Dynamic): Int = sender.id.asInstanceOf[Int]

  // Send list changes to this window, and stop its sessions once its page is gone
  private def watch(sender: js.Dynamic, sessions: AgentSessions): Int =
    val id = windowOf(sender)
    if !windows.contains(id) then
      windows(id) = sender
      sender.on("did-navigate", () => sessions.windowGone(id))
      sender.on("render-process-gone", () => sessions.windowGone(id))
      sender.once(
        "destroyed",
        () =>
          windows.remove(id)
          sessions.windowGone(id)
      )
    id

  private def size(v: js.Any, default: Int): Int =
    (v: Any) match
      case d: Double if d >= 1 && d <= 10000 =>
        d.toInt
      case _ =>
        default

  private def runNumber(v: js.Any): Int =
    (v: Any) match
      case d: Double =>
        d.toInt
      case _ =>
        0

  private def withId(args: js.Array[js.Any])(f: String => js.Any): js.Any =
    if js.typeOf(args(0)) == "string" then
      f(args(0).toString)
    else
      null

  private type Handler = (js.Dynamic, js.Array[js.Any]) => js.Any

  // JavaScript passes undefined for missing arguments
  private def listener(
      channel: String,
      f: Handler
  ): js.Function6[js.Dynamic, js.Any, js.Any, js.Any, js.Any, js.Any, js.Any] =
    (event, a, b, c, d, e) =>
      if senderCheck.isAllowedSender(event) then
        f(event.sender, js.Array(a, b, c, d, e))
      else
        warn(s"Rejected ${channel} from a frame that may not use sessions")
        null

  private def handle(ipcMain: js.Dynamic, channel: String)(f: Handler): Unit =
    ipcMain.applyDynamic("handle")(channel, listener(channel, f))

  private def on(ipcMain: js.Dynamic, channel: String)(
      f: (js.Dynamic, js.Array[js.Any]) => Any
  ): Unit = ipcMain.on(
    channel,
    listener(
      channel,
      (sender, args) =>
        f(sender, args)
        null
    )
  )

end SessionBridge

/** The native dialogs of Electron's main process, attached to the window that asked. */
class NativeDialogs(electron: js.Dynamic):
  private def windowOf(sender: js.Dynamic): js.Dynamic = electron
    .BrowserWindow
    .fromWebContents(sender)

  private def ask(result: js.Dynamic) = result.asInstanceOf[js.Promise[js.Dynamic]].toFuture

  def pickFolder(sender: js.Dynamic, title: String, start: Option[String]) = ask(
    electron
      .dialog
      .showOpenDialog(
        windowOf(sender),
        js.Dynamic
          .literal(
            message = title,
            title = title,
            buttonLabel = "Open",
            defaultPath = start.orUndefined,
            properties = js.Array("openDirectory", "createDirectory")
          )
      )
  ).map { r =>
    if r.canceled.asInstanceOf[Boolean] then
      None
    else
      r.filePaths.asInstanceOf[js.Array[String]].headOption
  }

  def confirm(sender: js.Dynamic, message: String, detail: String, action: String) = ask(
    electron
      .dialog
      .showMessageBox(
        windowOf(sender),
        js.Dynamic
          .literal(
            `type` = "warning",
            message = message,
            detail = detail,
            buttons = js.Array(action, "Cancel"),
            defaultId = 1,
            cancelId = 1
          )
      )
  ).map(_.response.asInstanceOf[Int] == 0)

end NativeDialogs
