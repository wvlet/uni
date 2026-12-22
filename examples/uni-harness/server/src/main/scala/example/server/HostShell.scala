package example.server

import example.api.{AgentKind, AgentProgram}
import wvlet.uni.cli.term.PtyProcess
import wvlet.uni.log.LogSupport

import scala.collection.mutable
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

  /**
    * A running process. A pid is reused after its process ends, but not with the same start time.
    */
  private[server] case class Process(pid: Int, parent: Int, startedAt: String):
    // The parent is left out, because it changes when the parent ends
    def isSame(p: Process): Boolean = pid == p.pid && startedAt == p.startedAt

  // What was told to end, and may still run
  private val ending = mutable.ListBuffer.empty[Seq[Process]]

  /**
    * End a program and the processes it started. An agent CLI runs commands in process groups of
    * their own, which don't get the hangup of the pty and would go on changing the project. What
    * still runs after `graceMillis` is killed.
    */
  def killTree(pty: PtyProcess, graceMillis: Int = 3000): Unit =
    pty.pid.filterNot(_ => isWindows) match
      case Some(root) =>
        val all = freeze(Seq(root))
        all.filter(_.pid != root).foreach(p => signal(p.pid, "SIGTERM"))
        pty.kill()
        signal(root, "SIGCONT")
        all.foreach(p => signal(p.pid, "SIGCONT"))
        ending += all
        js.timers
          .setTimeout(graceMillis.toDouble) {
            val left = processes().filter(p => all.exists(p.isSame))
            // They may have started more since
            val killed = freeze(left.map(_.pid))
            killed.foreach(p => signal(p.pid, "SIGKILL"))
            ending -= all
            ending += killed
          }
      case None =>
        pty.kill()

  /**
    * Completes once nothing that [[killTree]] ended still runs, or after `maxMillis`. None when
    * nothing does already.
    */
  def whenAllEnded(maxMillis: Int = 6000): Option[Future[Unit]] =
    def isEnding =
      ending.filterInPlace(_.exists(p => isAlive(p.pid)))
      ending.nonEmpty
    Option.when(isEnding) {
      val done                   = Promise[Unit]()
      def check(left: Int): Unit =
        if left > 0 && isEnding then
          js.timers.setTimeout(50)(check(left - 50))
        else
          done.success(())
      check(maxMillis)
      done.future
    }

  // Pauses the programs and everything below them, so that nothing can start another process
  // between the listing and the kill. Returns all of them.
  private def freeze(roots: Seq[Int]): Seq[Process] =
    @scala.annotation.tailrec
    def loop(known: Seq[Process], rounds: Int): Seq[Process] =
      val more = treesIn(processes(), roots).filterNot(p => known.exists(p.isSame))
      more.foreach(p => signal(p.pid, "SIGSTOP"))
      if more.isEmpty || rounds == 0 then
        known ++ more
      else
        loop(known ++ more, rounds - 1)
    if roots.isEmpty then
      Seq.empty
    else
      roots.foreach(signal(_, "SIGSTOP"))
      loop(Seq.empty, 10)

  private def signal(pid: Int, name: String): Unit =
    try
      process.kill(pid, name)
    catch
      case NonFatal(_) =>
        // It has already ended
        ()

  private[server] def isAlive(pid: Int): Boolean =
    try
      process.kill(pid, 0)
      true
    catch
      case NonFatal(_) =>
        false

  private[server] def processes(): Seq[Process] =
    try
      val out = module("child_process").execFileSync(
        "ps",
        js.Array("-A", "-o", "pid=,ppid=,lstart="),
        js.Dynamic.literal(encoding = "utf8", timeout = 3000, maxBuffer = 16 * 1024 * 1024)
      )
      parseProcesses(out.toString)
    catch
      case NonFatal(e) =>
        warn("Could not list the processes a session started", e)
        Seq.empty

  private[server] def parseProcesses(ps: String): Seq[Process] =
    val line = """\s*(\d+)\s+(\d+)\s+(.*?)\s*""".r
    ps.linesIterator
      .collect { case line(pid, parent, startedAt) =>
        Process(pid.toInt, parent.toInt, startedAt)
      }
      .toSeq

  /** The processes with the pids `roots`, and the ones below them. */
  private[server] def treesIn(all: Seq[Process], roots: Seq[Int]): Seq[Process] =
    val children                       = all.groupBy(_.parent)
    def tree(p: Process): Seq[Process] = p +: children.getOrElse(p.pid, Seq.empty).flatMap(tree)
    all.filter(p => roots.contains(p.pid)).flatMap(tree).distinct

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
    val result = Promise[String]()
    val output = StringBuilder()
    // `detached` gives the interactive shell a session of its own, so it can't take over the
    // terminal that `pnpm dev` runs in. Without a stdin, startup files that read input don't wait
    val child = module("child_process").spawn(
      c.file,
      js.Array(c.args*),
      js.Dynamic.literal(detached = true, stdio = js.Array("ignore", "pipe", "ignore"))
    )
    child.stdout.setEncoding("utf8")
    child.stdout.on("data", (s: String) => output.append(s))
    val timer =
      js.timers
        .setTimeout(10000) {
          warn(s"${c.file} did not report its PATH in time; using the app's own")
          // The negative pid also stops what the startup files started
          try
            process.kill(-child.pid.asInstanceOf[Int], "SIGKILL")
          catch
            case NonFatal(_) =>
              ()
          result.trySuccess("")
        }
    def finish(): Unit =
      js.timers.clearTimeout(timer)
      result.trySuccess(output.result())
    child.on("error", (_: js.Any) => finish())
    child.on("close", (_: js.Any) => finish())
    result.future

  end run

end HostShell
