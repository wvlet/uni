package example.renderer

import example.api.{
  AgentKind,
  AgentProgram,
  FolderChoices,
  FolderList,
  ProgramList,
  SessionInfo,
  SessionList
}
import wvlet.uni.rx.{Rx, RxComputed, RxVar}
import wvlet.uni.weaver.Weaver

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.scalajs.js

/** The main process's sessions, as the Agents view uses them. Tests pass their own. */
trait SessionClient:
  def programs(): Future[Seq[AgentProgram]]
  def list(): Future[Seq[SessionInfo]]

  def folders(): Future[FolderChoices]

  /** The folders inside `path`, which may start with `~`. */
  def listFolder(path: String): Future[FolderList]

  /** Remember a folder as the latest one. None when there is no such folder. */
  def useFolder(path: String): Future[Option[String]]

  /** Ask for a folder in the system dialog. None when the user cancels. */
  def browse(start: String): Future[Option[String]]

  /** Add a session in `folder`, and return its id. */
  def create(kind: AgentKind, folder: String): Future[String]

  /** Point a session at another folder. */
  def move(id: String, folder: String): Future[Unit]

  /** Remove a session, asking first while it runs. False when the user cancels. */
  def remove(id: String): Future[Boolean]

  /** Start the program. Its output and exit come back with the same `run` number. */
  def start(id: String, cols: Int, rows: Int, resume: Boolean, run: Int): Unit
  def stop(id: String): Unit
  def write(id: String, data: String): Unit
  def resize(id: String, cols: Int, rows: Int): Unit
  def onData(f: (String, Int, String) => Unit): Unit
  def onExit(f: (String, Int, Int) => Unit): Unit
  def onChanged(f: () => Unit): Unit

end SessionClient

object SessionClient:
  /** The client over the preload script's `uniSessions`, absent in a browser. */
  def fromPreload(): Option[SessionClient] = Ui.preloadBridge("uniSessions").map(PreloadClient(_))

  private class PreloadClient(bridge: js.Dynamic) extends SessionClient:
    private def ask(result: js.Dynamic): Future[Any] = result.asInstanceOf[js.Promise[Any]].toFuture

    override def programs(): Future[Seq[AgentProgram]] = ask(bridge.programs()).map(json =>
      Weaver.fromJson[ProgramList](json.toString).programs
    )

    override def list(): Future[Seq[SessionInfo]] = ask(bridge.list()).map(json =>
      Weaver.fromJson[SessionList](json.toString).sessions
    )

    override def folders(): Future[FolderChoices] = ask(bridge.folders()).map(json =>
      Weaver.fromJson[FolderChoices](json.toString)
    )

    override def listFolder(path: String): Future[FolderList] = ask(bridge.listFolder(path)).map(
      json => Weaver.fromJson[FolderList](json.toString)
    )

    override def useFolder(path: String): Future[Option[String]] = ask(bridge.useFolder(path)).map(
      p => Option(p).map(_.toString)
    )

    override def browse(start: String): Future[Option[String]] = ask(bridge.browse(start)).map(p =>
      Option(p).map(_.toString)
    )

    override def create(kind: AgentKind, folder: String): Future[String] = ask(
      bridge.create(kind.toString, folder)
    ).map(_.toString)

    override def move(id: String, folder: String): Future[Unit] = ask(bridge.move(id, folder)).map(
      _ => ()
    )

    override def remove(id: String): Future[Boolean] = ask(bridge.remove(id)).map(_ == true)
    override def start(id: String, cols: Int, rows: Int, resume: Boolean, run: Int): Unit = bridge
      .start(id, cols, rows, resume, run)

    override def stop(id: String): Unit                         = bridge.stop(id)
    override def write(id: String, data: String): Unit          = bridge.write(id, data)
    override def resize(id: String, cols: Int, rows: Int): Unit = bridge.resize(id, cols, rows)
    override def onData(f: (String, Int, String) => Unit): Unit = bridge.onData(
      f: js.Function3[String, Int, String, Unit]
    )

    override def onExit(f: (String, Int, Int) => Unit): Unit = bridge.onExit(
      f: js.Function3[String, Int, Int, Unit]
    )

    override def onChanged(f: () => Unit): Unit = bridge.onChanged(f: js.Function0[Unit])

  end PreloadClient

end SessionClient

/**
  * The sessions the Agents view shows, and the actions on them. The main process owns the list;
  * this store reads it again whenever it changes.
  *
  * @param isShown
  *   whether the user can see the selected session now, so its bell needs no mark
  */
class SessionStore(val client: SessionClient, isShown: () => Boolean = () => true):
  val sessions: RxVar[Seq[SessionInfo]] = Rx.variable(Seq.empty)

  /** None until the main process has looked the programs up. */
  val programs: RxVar[Option[Seq[AgentProgram]]] = Rx.variable(None)
  val selected: RxVar[Option[String]]            = Rx.variable(None)

  /** Where the next session starts. */
  val folder: RxVar[Option[String]] = Rx.variable(None)
  val home: RxVar[Option[String]]   = Rx.variable(None)
  val pickerOpen: RxVar[Boolean]    = Rx.variable(false)

  // The session to start once the user has chosen a folder
  private var waiting = Option.empty[AgentKind]
  pickerOpen.run { open =>
    if !open then
      waiting = None
  }

  /** Sessions that rang the bell while out of view. */
  val attention: RxVar[Set[String]] = Rx.variable(Set.empty)

  /** The title each running program set, such as the topic of a conversation. */
  val titles: RxVar[Map[String, String]] = Rx.variable(Map.empty)
  val error: RxVar[Option[String]]       = Rx.variable(None)

  val current: RxComputed[Option[SessionInfo]] =
    Rx.computed(sessions, selected)((all, id) => all.find(s => id.contains(s.id)))

  // A session's terminal lives as long as the session is listed, so its output survives switching
  private var terminals = Map.empty[String, SessionTerminal]

  client.onData((id, run, data) => terminal(id).receive(run, data))
  client.onExit { (id, run, code) =>
    if terminal(id).exited(run, code) then
      titles.update(_ - id)
  }

  client.onChanged(() => refresh())

  def load(): Future[Unit] =
    client.programs().foreach(ps => programs := Some(ps))
    client
      .folders()
      .foreach { c =>
        home := c.home
        if folder.get.isEmpty then
          folder := c.recent.headOption
      }
    refresh()

  def refresh(): Future[Unit] = report {
    client
      .list()
      .map { all =>
        val ids = all.map(_.id).toSet
        terminals = terminals.filter((id, _) => ids(id))
        titles.update(_.filter((id, _) => ids(id)))
        attention.update(_.filter(ids))
        sessions := all
        if !selected.get.exists(ids) then
          selected := all.headOption.map(_.id)
          if isShown() then
            seen()
      }
  }

  def terminal(id: String): SessionTerminal = terminals.getOrElse(
    id, {
      val t = SessionTerminal(
        id,
        client,
        onTitle = title => titles.update(_ + (id -> title)),
        onBell =
          () =>
            if !(selected.get.contains(id) && isShown()) then
              attention.update(_ + id)
      )
      terminals += id -> t
      t
    }
  )

  def select(id: String): Unit =
    selected := Some(id)
    seen()

  /** The selected session is in view: clear its bell mark. */
  def seen(): Unit = selected.get.foreach(id => attention.update(_ - id))

  /** Start a new session in the working folder, asking for one first if none is chosen. */
  def create(kind: AgentKind): Future[Unit] =
    folder.get match
      case Some(f) =>
        report {
          client
            .create(kind, f)
            .flatMap { id =>
              refresh().map { _ =>
                select(id)
                start(id, resume = false)
              }
            }
        }
      case None =>
        waiting = Some(kind)
        pickerOpen := true
        Future.unit

  /** Work in `path` from now on, and start the session that waited for a folder. */
  def useFolder(path: String): Unit =
    folder := Some(path)
    val next = waiting
    waiting = None
    next.foreach(create)

  def start(id: String, resume: Boolean): Unit =
    titles.update(_ - id)
    terminal(id).start(resume)

  def stop(id: String): Unit =
    client.stop(id)
    titles.update(_ - id)
    terminal(id).stopped()

  def move(id: String, folder: String): Future[Unit] = report(client.move(id, folder))
  def remove(id: String): Future[Unit]               = report(client.remove(id).map(_ => ()))

  private def report(f: Future[Unit]): Future[Unit] =
    error := None
    f.recover { case e: Throwable =>
      error := Some(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
    }

end SessionStore
