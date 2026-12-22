package example.server

import example.api.{AgentKind, AgentSession, SessionInfo, SessionStatus}
import wvlet.uni.cli.term.{PtyOptions, PtyProcess}
import wvlet.uni.log.LogSupport
import wvlet.uni.util.settings.{SettingStore, StoreBackend}
import wvlet.uni.weaver.Weaver

import scala.collection.mutable
import scala.util.control.NonFatal

/** What [[AgentSessions]] saves in `sessions.json`. Terminal output is not saved. */
case class SavedSessions(
    sessions: Seq[AgentSession] = Seq.empty,
    recentFolders: Seq[String] = Seq.empty
) derives Weaver

/** What [[AgentSessions]] needs from the machine it runs on. */
trait SessionHost:
  def spawn(
      kind: AgentKind,
      launch: Launch,
      bridge: Option[BridgeAccess],
      options: PtyOptions
  ): PtyProcess

  /** End a program and everything it started. */
  def kill(pty: PtyProcess): Unit

  def isFolder(path: String): Boolean
  def newConversationId(): String
  def now(): Long

  /** Open the agent bridge to one session of `window`. None when the bridge is off. */
  def grantBridge(window: Int): Option[BridgeAccess]
  def revokeBridge(access: BridgeAccess): Unit

  /** `run` is the number the window gave to [[AgentSessions.start]], so it can tell runs apart. */
  def onData(window: Int, id: String, run: Int, data: String): Unit
  def onExit(window: Int, id: String, run: Int, code: Int): Unit

  /** The session list changed, for every window. */
  def onChanged(): Unit

end SessionHost

/**
  * The agent sessions of all windows. A session belongs to the window that started it until its
  * program ends: only that window can write to it, and it stops when the window goes away. A
  * stopped session can be started from any window.
  */
class AgentSessions(backend: StoreBackend, host: SessionHost) extends LogSupport:
  import AgentSessions.*

  private val store   = SettingStore.of[SavedSessions].withBackend(backend).load(fileName)
  private val running = mutable.LinkedHashMap.empty[String, Running]
  // How each session's last run in this app ended. A session with no entry is stopped
  private val ended = mutable.Map.empty[String, Ended]

  private def saved: SavedSessions = store.get

  /** Folders to offer for a new session, latest first, without those that are gone. */
  def recentFolders: Seq[String] =
    (saved.recentFolders ++ saved.sessions.sortBy(s => -s.createdAt).map(_.folder))
      .distinct
      .filter(host.isFolder)
      .take(maxRecentFolders)

  /** Put a folder first in [[recentFolders]]. False when there is no such folder. */
  def useFolder(folder: String): Boolean =
    val found = host.isFolder(folder)
    if found then
      store.set(saved.copy(recentFolders = withRecent(folder)))
    found

  private def withRecent(folder: String): Seq[String] = (folder +: saved.recentFolders)
    .distinct
    .take(maxRecentFolders)

  def list(window: Int): Seq[SessionInfo] = saved
    .sessions
    .sortBy(s => -s.createdAt)
    .map { s =>
      running.get(s.id) match
        case Some(r) =>
          SessionInfo(
            s,
            SessionStatus.Running,
            elsewhere = r.window != window,
            bridged = r.bridge.isDefined
          )
        case None =>
          ended.get(s.id) match
            case Some(Ended.WithCode(code)) =>
              SessionInfo(s, SessionStatus.Exited, exitCode = Some(code))
            case Some(Ended.WithError(message)) =>
              SessionInfo(s, SessionStatus.Stopped, error = Some(message))
            case None =>
              SessionInfo(s, SessionStatus.Stopped)
    }

  /** Add a session in `folder`. It starts once the window calls [[start]] with its size. */
  def create(kind: AgentKind, folder: String): AgentSession =
    val nextId =
      saved.sessions.flatMap(_.id.stripPrefix("s-").toIntOption).maxOption.getOrElse(0) + 1
    val s = AgentSession(s"s-${nextId}", kind, folder, host.now())
    store.set(SavedSessions(saved.sessions :+ s, withRecent(folder)))
    host.onChanged()
    s

  /**
    * Point a session at another folder. Its conversation belongs to the old one, so it is dropped.
    */
  def moveTo(window: Int, id: String, folder: String): Unit =
    if canChange(window, id) then
      halt(id)
      ended.remove(id)
      update(id)(_.copy(folder = folder, conversationId = None, hasRun = false))
      store.set(saved.copy(recentFolders = withRecent(folder)))
      host.onChanged()

  /** Start a session's program, replacing one that this window still runs. */
  def start(
      window: Int,
      id: String,
      cols: Int,
      rows: Int,
      resume: Boolean,
      runNumber: Int = 0
  ): Unit = find(id)
    .filter(_ => canChange(window, id))
    .foreach { s =>
      halt(id)
      if host.isFolder(s.folder) then
        launch(window, s, cols, rows, resume, runNumber)
      else
        ended(id) = Ended.WithError(s"The folder ${s.folder} no longer exists")
      host.onChanged()
    }

  private def launch(
      window: Int,
      s: AgentSession,
      cols: Int,
      rows: Int,
      resume: Boolean,
      runNumber: Int
  ): Unit =
    val how =
      if resume && s.canResume then
        Launch.Resume(s.conversationId)
      else
        Launch.Fresh(host.newConversationId())
    // A shell runs whatever the user types, so it gets no access to the app
    val bridge =
      if s.kind == AgentKind.Shell then
        None
      else
        host.grantBridge(window)
    try
      val pty = host.spawn(
        s.kind,
        how,
        bridge,
        PtyOptions(cols = cols, rows = rows).withCwd(s.folder)
      )
      val run = Running(window, pty, bridge)
      running(s.id) = run
      ended.remove(s.id)
      update(s.id) { saved =>
        val conversation =
          how match
            case Launch.Fresh(id) if s.kind == AgentKind.ClaudeCode =>
              Some(id)
            case _ =>
              saved.conversationId
        saved.copy(conversationId = conversation, hasRun = true)
      }
      // A replaced or stopped run is no longer in `running`, so its late output goes nowhere
      def isCurrent: Boolean = running.get(s.id).exists(_ eq run)
      pty.onData { data =>
        if isCurrent then
          host.onData(window, s.id, runNumber, data)
      }
      pty.onExit { code =>
        if isCurrent then
          release(s.id)
          ended(s.id) = Ended.WithCode(code)
          host.onExit(window, s.id, runNumber, code)
          host.onChanged()
      }
    catch
      case NonFatal(e) =>
        bridge.foreach(host.revokeBridge)
        warn(s"Could not start ${s.kind.label}", e)
        ended(s.id) = Ended.WithError(s"Could not start ${s.kind.label}: ${e.getMessage}")
    end try

  end launch

  def write(window: Int, id: String, data: String): Unit = owned(window, id).foreach(
    _.pty.write(data)
  )

  def resize(window: Int, id: String, cols: Int, rows: Int): Unit = owned(window, id).foreach(
    _.pty.resize(cols, rows)
  )

  def stop(window: Int, id: String): Unit =
    if owned(window, id).isDefined then
      halt(id)
      ended.remove(id)
      host.onChanged()

  def remove(window: Int, id: String): Unit =
    if canChange(window, id) then
      halt(id)
      ended.remove(id)
      store.set(saved.copy(sessions = saved.sessions.filterNot(_.id == id)))
      host.onChanged()

  def find(id: String): Option[AgentSession] = saved.sessions.find(_.id == id)

  /** The sessions that stop when `window` goes away. */
  def runningIn(window: Int): Seq[AgentSession] = running
    .collect {
      case (id, r) if r.window == window =>
        id
    }
    .toSeq
    .flatMap(find)

  /** The window closed, reloaded, or crashed: stop its sessions. */
  def windowGone(window: Int): Unit =
    val ids = runningIn(window).map(_.id)
    ids.foreach(halt)
    if ids.nonEmpty then
      host.onChanged()

  private def owned(window: Int, id: String): Option[Running] = running
    .get(id)
    .filter(_.window == window)

  // A session that another window runs belongs to that window
  private def canChange(window: Int, id: String): Boolean = running
    .get(id)
    .forall(_.window == window)

  private def release(id: String): Option[Running] =
    val r = running.remove(id)
    r.flatMap(_.bridge).foreach(host.revokeBridge)
    r

  private def halt(id: String): Unit = release(id).foreach(r => host.kill(r.pty))

  private def update(id: String)(f: AgentSession => AgentSession): Unit = store.set(
    saved.copy(sessions =
      saved
        .sessions
        .map(s =>
          if s.id == id then
            f(s)
          else
            s
        )
    )
  )

end AgentSessions

object AgentSessions:
  /** The file that holds the sessions, next to `conversations.json`. */
  val fileName = "sessions.json"

  private val maxRecentFolders = 8

  private class Running(val window: Int, val pty: PtyProcess, val bridge: Option[BridgeAccess])

  private enum Ended:
    case WithCode(code: Int)
    case WithError(message: String)

end AgentSessions
