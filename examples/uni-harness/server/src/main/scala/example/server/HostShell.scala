package example.server

import example.api.{AgentKind, AgentProgram}
import wvlet.uni.log.LogSupport

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.{Future, Promise}
import scala.scalajs.js
import scala.util.control.NonFatal

/** The user's shell and environment, on the machine the Electron main process runs on. */
object HostShell extends LogSupport:
  private def process: js.Dynamic              = js.Dynamic.global.process
  private def module(name: String): js.Dynamic = process.getBuiltinModule(s"node:${name}")
  private lazy val fs                          = module("fs")
  private lazy val path                        = module("path")

  def isWindows: Boolean = process.platform.toString == "win32"

  def env(name: String): Option[String] =
    val v = process.env.selectDynamic(name)
    if js.isUndefined(v) || v == null then
      None
    else
      Some(v.toString)

  def defaultShell: String =
    if isWindows then
      env("COMSPEC").getOrElse("powershell.exe")
    else
      env("SHELL").getOrElse("/bin/sh")

  def homeDir: Option[String] = env("HOME").orElse(env("USERPROFILE"))

  def isFolder(dir: String): Boolean =
    try
      fs.statSync(dir).isDirectory().asInstanceOf[Boolean]
    catch
      case NonFatal(_) =>
        false

  /** Which programs a session can run, looked up on the `PATH` a session would have. */
  def programs(): Future[Seq[AgentProgram]] = searchPath().map { dirs =>
    AgentKind
      .values
      .toSeq
      .map(k =>
        AgentProgram(k, installed = k.program.forall(p => dirs.exists(d => hasProgram(d, p))))
      )
  }

  private def hasProgram(dir: String, name: String): Boolean =
    val names =
      if isWindows then
        Seq(s"${name}.exe", s"${name}.cmd")
      else
        Seq(name)
    names.exists { n =>
      try
        fs.accessSync(path.join(dir, n), fs.constants.X_OK)
        true
      catch
        case NonFatal(_) =>
          false
    }

  // An app opened from Finder has a short PATH, so ask the user's own shell for its PATH
  private def searchPath(): Future[Seq[String]] =
    val own = env("PATH").getOrElse("")
    val out =
      if isWindows then
        Future.successful(own)
      else
        val c = AgentCommand.inLoginShell(defaultShell, isWindows, "/usr/bin/env", Seq.empty)
        run(c).map(pathIn(_).getOrElse(own))
    out.map(_.split(path.delimiter.toString).toSeq.filter(_.nonEmpty))

  /** The `PATH` in the output of `env`, after anything the startup files printed. */
  private[server] def pathIn(output: String): Option[String] = output
    .linesIterator
    .filter(_.startsWith("PATH="))
    .toSeq
    .lastOption
    .map(_.stripPrefix("PATH="))

  private def run(c: LaunchCommand): Future[String] =
    val result                                               = Promise[String]()
    val callback: js.Function3[js.Any, js.Any, js.Any, Unit] =
      (error, stdout, _) =>
        if error != null then
          warn(s"${c.file} did not report its PATH; using the app's own")
        result.trySuccess(stdout.toString)
    val child = module("child_process").execFile(
      c.file,
      js.Array(c.args*),
      js.Dynamic.literal(timeout = 10000, killSignal = "SIGKILL"),
      callback
    )
    // A startup file that reads input gets end-of-file instead of waiting
    child.stdin.end()
    result.future

end HostShell
