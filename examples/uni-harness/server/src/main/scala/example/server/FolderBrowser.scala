package example.server

import example.api.FolderList

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*

/** Lists folders for the folder picker of the Agents view. */
object FolderBrowser:
  private val maxNames = 2000

  private def module(name: String): js.Dynamic = js
    .Dynamic
    .global
    .process
    .getBuiltinModule(s"node:${name}")

  private lazy val fs   = module("fs").promises
  private lazy val path = module("path")

  /** The absolute path for what a user typed, where a leading `~` is the home folder. */
  def resolve(text: String): String =
    val home = HostShell.homeDir.getOrElse("/")
    val t    = text.trim
    if t == "~" || t.startsWith("~/") || t.startsWith("~\\") then
      path.resolve(home, s"./${t.drop(2)}").toString
    else
      path.resolve(home, t).toString

  /** The folders inside `text`, and links to folders. Names that start with a dot come last. */
  def list(text: String): Future[FolderList] =
    val folder = resolve(text)
    val parent = Some(path.dirname(folder).toString).filter(_ != folder)
    fs.readdir(folder, js.Dynamic.literal(withFileTypes = true))
      .asInstanceOf[js.Promise[js.Array[js.Dynamic]]]
      .toFuture
      .flatMap(entries => Future.sequence(entries.toSeq.map(folderName(folder, _))))
      .map { names =>
        val sorted = names.flatten.sortBy(n => (n.startsWith("."), n.toLowerCase))
        FolderList(folder, parent, sorted.take(maxNames))
      }
      .recover { case e: Throwable =>
        FolderList(folder, parent, error = Some(reason(e)))
      }

  private def folderName(folder: String, entry: js.Dynamic): Future[Option[String]] =
    val name = entry.name.toString
    if entry.isDirectory().asInstanceOf[Boolean] then
      Future.successful(Some(name))
    else if entry.isSymbolicLink().asInstanceOf[Boolean] then
      fs.stat(path.join(folder, name))
        .asInstanceOf[js.Promise[js.Dynamic]]
        .toFuture
        .map(s => Option.when(s.isDirectory().asInstanceOf[Boolean])(name))
        .recover { case _: Throwable =>
          None
        }
    else
      Future.successful(None)

  private def reason(e: Throwable): String =
    val code =
      e match
        case js.JavaScriptException(err) =>
          err.asInstanceOf[js.Dynamic].code.toString
        case _ =>
          ""
    code match
      case "ENOENT" | "ENOTDIR" =>
        "No such folder"
      case "EACCES" | "EPERM" =>
        "No permission to read this folder"
      case _ =>
        "Could not read this folder"

end FolderBrowser
