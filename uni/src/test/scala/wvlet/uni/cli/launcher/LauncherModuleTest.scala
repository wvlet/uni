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
package wvlet.uni.cli.launcher

import wvlet.uni.test.UniTest

object LauncherModuleTest:

  class App(
      @option(prefix = "-l,--loglevel", description = "Log level")
      logLevel: String = "info",
      @option(prefix = "--debug", description = "Debug mode")
      debug: Boolean = false
  ):
    @command(description = "Run a query", category = "Query")
    def run(
        @argument(name = "query", description = "Query")
        query: String
    ): String = s"run ${query}"

    @command(description = "Create a project", category = "Project")
    def init(): String = "init"

    @command(description = "Upgrade")
    def upgrade(): String = "upgrade"

  class ServerCommand:
    @command(description = "Start a server")
    def start(
        @option(prefix = "--port", description = "Port")
        port: Int = 8080
    ): String = s"start ${port}"

  class JobCommand:
    @command(description = "List jobs")
    def list(
        @option(prefix = "--limit", description = "Limit")
        limit: Int = 10,
        @option(prefix = "-p,--aws-profile", description = "AWS profile")
        profile: Option[String] = None
    ): String = s"list ${limit}"

    @command(description = "Submit a job")
    def submit(): String = "submit"

  class TokenCommand:
    @command(description = "List tokens")
    def list(): String = "list tokens"

  @command(description = "Run flows", category = "Flows")
  class FlowCommand:
    @command(description = "Show a flow")
    def show(name: String): String = s"show ${name}"

  class AppWithArgument(
      @argument(name = "file", description = "File")
      val file: String = ""
  ):
    @command(description = "Build")
    def build(): String = "build"

  class AppWithDefault:
    @command(description = "Start", isDefault = true)
    def start(
        @option(prefix = "--port", description = "Port")
        port: Int = 8080
    ): String = s"start ${port}"

  case class GlobalOptions(
      @option(prefix = "-l,--loglevel", description = "Log level")
      logLevel: String = "info",
      @option(prefix = "--region", description = "Region")
      region: String = ""
  )

  class SharedApp(opts: GlobalOptions):
    @command(description = "Show options")
    def show(): String = s"app ${opts}"

  // Doesn't take the options, but its modules can
  class SharedGroup:
    @command(description = "Ping")
    def ping(): String = "ping"

  class SharedModule(
      opts: GlobalOptions,
      @option(prefix = "--dry-run", description = "Dry run")
      dryRun: Boolean = false
  ):
    @command(description = "Show options")
    def show(): String = s"module ${opts} ${dryRun}"

  case class ModuleOptions(
      global: GlobalOptions,
      @option(prefix = "--limit", description = "Limit")
      limit: Int = 10
  )

  class NestedOptionsModule(opts: ModuleOptions):
    @command(description = "Show options")
    def show(): String = s"${opts}"

  class DefaultOptionsModule(opts: ModuleOptions = ModuleOptions(GlobalOptions("warn"), 5)):
    @command(description = "Show options")
    def show(): String = s"${opts}"

  class MethodOptionsModule:
    @command(description = "Show options")
    def show(opts: GlobalOptions): String = s"${opts}"

  class WrappedApp(opts: ModuleOptions)

  /**
    * Records the contents of each help message and its text without colors
    */
  class RecordingPrinter extends DefaultHelpPrinter:
    var helps: Seq[CommandHelp] = Nil
    var texts: Seq[String]      = Nil

    override def render(help: CommandHelp): String =
      helps = helps :+ help
      texts = texts :+ super.render(help).replaceAll("\u001b\\[[0-9;]*m", "")
      ""

end LauncherModuleTest

class LauncherModuleTest extends UniTest:
  import LauncherModuleTest.*

  private val server: CommandLauncher = CommandLauncher
    .of[ServerCommand]("server", "Work with a server", category = "Server")
    .addModule[JobCommand]("job", "Manage jobs")
    .addModule[TokenCommand]("token", "Manage tokens", category = "Access")

  private val app: Launcher = Launcher
    .of[App]
    .withProgramName("app")
    .addModule[FlowCommand]("flow", "Run flows", category = "Project")
    .addModule(server)

  private def helpOf(launcher: Launcher, args: String*): CommandHelp =
    val printer = RecordingPrinter()
    val result  = launcher.withHelpPrinter(printer).execute(args)
    result.showedHelp shouldBe true
    printer.helps.size shouldBe 1
    printer.helps.head

  private def resultOf(launcher: Launcher, args: String*): Option[Any] = launcher
    .execute(args)
    .executedMethod
    .map(_._2)

  test("should run the commands of nested modules") {
    resultOf(app, "server", "start", "--port", "1") shouldBe Some("start 1")
    resultOf(app, "server", "job", "list", "--limit", "3") shouldBe Some("list 3")
    resultOf(app, "--debug", "server", "token", "list") shouldBe Some("list tokens")
    resultOf(app, "flow", "show", "f") shouldBe Some("show f")
  }

  test("should show the whole command in help") {
    helpOf(app, "-h").commandName shouldBe "app"
    helpOf(app, "run", "-h").commandName shouldBe "app run"
    helpOf(app, "server", "-h").commandName shouldBe "app server"
    helpOf(app, "server", "job", "-h").commandName shouldBe "app server job"
    helpOf(app, "server", "job", "list", "-h").commandName shouldBe "app server job list"
  }

  test("should show the path in help without a program name") {
    val launcher = app.withProgramName("")
    helpOf(launcher, "-h").commandName shouldBe "command"
    helpOf(launcher, "server", "job", "list", "-h").commandName shouldBe "server job list"
  }

  test("should show the help of a command line without a command") {
    for group <- Seq(Nil, Seq("server"), Seq("server", "job")) do
      val expected = helpOf(app, (group :+ "-h")*)
      helpOf(app, group*) shouldBe expected
      helpOf(app, (Seq("-l", "debug") ++ group)*) shouldBe expected
      helpOf(app, (group :+ "--debug")*) shouldBe expected
  }

  test("should not show help when turned off or when the class takes an argument") {
    app.withShowHelpOnNoArgs(false).execute(Seq("--debug")).showedHelp shouldBe false
    val result = Launcher.of[AppWithArgument].execute(Seq("a.txt"))
    result.showedHelp shouldBe false
    result.instance shouldMatch { case a: AppWithArgument =>
      a.file shouldBe "a.txt"
    }
  }

  test("should list commands by category, in the order of modules") {
    helpOf(app, "-h").categories shouldBe
      Seq(
        CommandCategory("Query", Seq("run" -> "Run a query")),
        CommandCategory("Project", Seq("init" -> "Create a project", "flow" -> "Run flows")),
        CommandCategory("Server", Seq("server" -> "Work with a server")),
        CommandCategory("", Seq("upgrade" -> "Upgrade"))
      )
    helpOf(app, "server", "-h").categories.map(_.name) shouldBe Seq("Access", "")
  }

  test("should use the category of the class unless addModule gives one") {
    val launcher = Launcher.of[App].addModule[FlowCommand]("flow", "")
    helpOf(launcher, "-h").categories.map(_.name) shouldContain "Flows"
  }

  test("should render categories as titles") {
    val printer = RecordingPrinter()
    app.withHelpPrinter(printer).execute(Seq("-h"))
    val text = printer.texts.head
    text shouldContain "usage: app [options] <command>\n"
    text shouldContain """
        |[Query]
        |  run       Run a query
        |
        |[Project]
        |  init      Create a project
        |  flow      Run flows
        |
        |[Server]
        |  server    Work with a server
        |
        |[commands]
        |  upgrade   Upgrade
        |""".stripMargin
  }

  test("should list all commands together without categories") {
    val printer = RecordingPrinter()
    Launcher
      .of[ServerCommand]
      .addModule[JobCommand]("job", "Manage jobs")
      .withHelpPrinter(printer)
      .execute(Seq("-h"))
    printer.texts.head shouldContain """
        |[commands]
        |  job     Manage jobs
        |  start   Start a server
        |""".stripMargin
  }

  test("should support help printers that don't know categories") {
    var calls                = Seq.empty[(String, Seq[String])]
    val printer: HelpPrinter =
      (name, _, _, _, _, commands) =>
        calls = calls :+ (name -> commands.map(_._1))
        ""
    app.withHelpPrinter(printer).execute(Seq("-h"))
    calls shouldBe Seq("app" -> Seq("run", "init", "flow", "server", "upgrade"))
  }

  test("should suggest the closest command") {
    def error(args: String*): UnknownCommandException = intercept[UnknownCommandException](
      app.execute(args)
    )

    error("server", "job", "lst").getMessage shouldBe
      "Unknown command: app server job lst. Did you mean `app server job list`? " +
      "`app server job --help` lists the commands"
    error("server", "job", "lst").commandPath shouldBe Seq("server", "job")
    error("server", "job", "lst").name shouldBe "lst"
    error("-l", "debug", "inti").getMessage shouldContain "Did you mean `app init`?"
    // In another group
    error("token").getMessage shouldContain "Did you mean `app server token`?"
    error("list").getMessage shouldContain
      "Did you mean `app server job list` or `app server token list`?"
    error("frobnicate").getMessage shouldBe
      "Unknown command: app frobnicate. `app --help` lists the commands"
  }

  test("should keep the short message of an unknown command without a program name") {
    val e = intercept[IllegalArgumentException] {
      app.withProgramName("").execute(Seq("server", "strt"))
    }
    e.getMessage shouldBe "Unknown command: strt"
  }

  test("should ignore unknown arguments by default") {
    resultOf(app, "server", "start", "--prot", "1", "x") shouldBe Some("start 8080")
  }

  test("should reject unknown arguments when asked") {
    val strict                                         = app.withRejectUnknownArgs(true)
    def error(args: String*): UnknownArgumentException = intercept[UnknownArgumentException](
      strict.execute(args)
    )

    error("server", "start", "--prot", "1").getMessage shouldBe
      "Unknown option: app server start --prot. Did you mean `--port`? " +
      "`app server start --help` lists the options"
    error("server", "start", "--prot", "1").commandPath shouldBe Seq("server", "start")
    error("--no-such", "init").getMessage shouldContain "Unknown option: app --no-such."
    error("server", "--no-such").getMessage shouldContain "Unknown option: app server --no-such."
    error("server", "job", "list", "--profile", "x").getMessage shouldContain
      "Did you mean `--aws-profile`?"
    // An option of the parent command
    error("server", "start", "--loglevl=debug").getMessage shouldContain
      "Did you mean `--loglevel`?"
    error("init", "shop").getMessage shouldBe
      "Unexpected argument of app init: shop. `app init --help` shows the arguments"
  }

  test("should not print the value of an unknown option") {
    val strict = app.withRejectUnknownArgs(true)
    for arg <- Seq("--pasword=s3cret", "--pasword:s3cret", "-ps3cret", "-Ppassword=s3cret") do
      val e = intercept[UnknownArgumentException](strict.execute(Seq("init", arg)))
      e.getMessage shouldNotContain "s3cret"
      e.argument shouldNotContain "s3cret"
  }

  test("should accept valid command lines when rejecting unknown arguments") {
    val strict = app.withRejectUnknownArgs(true)
    resultOf(strict, "-l", "debug", "run", "--", "q") shouldBe Some("run q")
    resultOf(strict, "server", "job", "list", "--limit=3", "--debug") shouldBe Some("list 3")
    helpOf(strict, "server", "start", "--no-such", "--help")
    helpOf(strict)
    intercept[UnknownCommandException](strict.execute(Seq("inti", "--no-such")))
    val withDefault = Launcher.of[AppWithDefault].withRejectUnknownArgs(true)
    resultOf(withDefault, "--port", "1") shouldBe Some("start 1")
    intercept[UnknownArgumentException](withDefault.execute(Seq("--prot", "1"))).getMessage shouldBe
      "Unknown option: --prot. Did you mean `--port`? `--help` lists the options"
  }

  test("should pass the option objects of parent commands to modules") {
    val launcher = Launcher
      .of[SharedApp]
      .addModule(
        CommandLauncher
          .of[SharedGroup]("group", "Group")
          .addModule[SharedModule]("module", "Module")
      )
    val expected = Some(s"module ${GlobalOptions("debug", "us")} true")
    for strict <- Seq(false, true) do
      val l = launcher.withRejectUnknownArgs(strict)
      // The global options can be before, between, and after the command names
      resultOf(l, "-l", "debug", "--region", "us", "group", "module", "show", "--dry-run") shouldBe
        expected
      resultOf(l, "group", "--region=us", "module", "--dry-run", "show", "-l", "debug") shouldBe
        expected
    helpOf(launcher, "group", "module", "-h").options.flatMap(_.prefixes) shouldContain "--region"
  }

  test("should share option objects nested in others, and with methods") {
    val launcher = Launcher
      .of[SharedApp]
      .addModule[NestedOptionsModule]("nested", "Nested")
      .addModule[DefaultOptionsModule]("default", "With a default")
      .addModule[MethodOptionsModule]("method", "Method")
    val global = GlobalOptions("debug")
    resultOf(launcher, "nested", "show", "-l", "debug") shouldBe Some(s"${ModuleOptions(global)}")
    resultOf(launcher, "-l", "debug", "default", "show") shouldBe
      Some(s"${ModuleOptions(global, 5)}")
    resultOf(launcher, "-l", "debug", "method", "show") shouldBe Some(s"${global}")

    val wrapped = Launcher.of[WrappedApp].addModule[SharedModule]("module", "Module")
    resultOf(wrapped, "-l", "debug", "module", "show") shouldBe Some(s"module ${global} false")
  }

  test("should read option values with line breaks, and name an option without its value") {
    val launcher = Launcher.of[SharedApp].withRejectUnknownArgs(true)
    resultOf(launcher, "--region=a\nb", "show") shouldBe
      Some(s"app ${GlobalOptions(region = "a\nb")}")
    intercept[UnknownArgumentException] {
      launcher.execute(Seq("--region=", "show"))
    }.getMessage shouldBe "Option --region requires a value. `--help` lists the options"
  }

end LauncherModuleTest
