package example.server

import example.api.AgentKind
import wvlet.uni.test.UniTest

import scala.scalajs.js

class AgentCommandTest extends UniTest:
  private val bridge = Some(BridgeAccess("http://127.0.0.1:4000/mcp", "secret-token"))

  private def command(kind: AgentKind, launch: Launch, shell: String = "/bin/zsh") = AgentCommand
    .forSession(kind, launch, bridge, shell, isWindows = false)

  test("the bridge token is in the environment and never on the command line") {
    for
      kind   <- Seq(AgentKind.ClaudeCode, AgentKind.Codex)
      launch <- Seq(Launch.Fresh("id-1"), Launch.Resume(Some("id-1")))
    do
      val c = command(kind, launch)
      c.args.mkString(" ") shouldNotContain "secret-token"
      c.args.mkString(" ") shouldContain AgentCommand.TokenVariable
      c.env shouldBe Map(AgentCommand.TokenVariable -> "secret-token")
  }

  test("Claude Code gets the harness's conversation id, and resumes it") {
    val args = AgentCommand.arguments(AgentKind.ClaudeCode, Launch.Fresh("id-1"), bridge)
    args.takeRight(2) shouldBe Seq("--session-id", "id-1")
    val json = js.JSON.parse(args(1))
    json.mcpServers.selectDynamic("uni-harness").headers.Authorization.toString shouldBe
      "Bearer ${UNI_HARNESS_MCP_TOKEN}"
    AgentCommand.arguments(AgentKind.ClaudeCode, Launch.Resume(Some("id-1")), None) shouldBe
      Seq("--resume", "id-1")
  }

  test("Codex resumes through its own picker") {
    AgentCommand.arguments(AgentKind.Codex, Launch.Fresh("x"), None) shouldBe Seq.empty
    AgentCommand.arguments(AgentKind.Codex, Launch.Resume(None), bridge).last shouldBe "resume"
  }

  test("a shell session gets no bridge token") {
    val c = command(AgentKind.Shell, Launch.Fresh("x"))
    c shouldBe LaunchCommand("/bin/zsh", Seq.empty)
  }

  test("the login shell passes arguments through unchanged") {
    val tricky = Seq("a b", "$HOME", "\"q\"", "it's", "*")
    val print  = "process.stdout.write(JSON.stringify(process.argv.slice(1)))"
    val node   = js.Dynamic.global.process.execPath.toString
    val c   = AgentCommand.inLoginShell("/bin/bash", false, node, Seq("-e", print, "--") ++ tricky)
    val out =
      js.Dynamic
        .global
        .require("child_process")
        .spawnSync(c.file, js.Array(c.args*), js.Dynamic.literal(encoding = "utf8", input = ""))
        .stdout
        .toString
    js.JSON
      .parse(out.substring(out.lastIndexOf("[\"a b")))
      .asInstanceOf[js.Array[String]]
      .toSeq shouldBe tricky
  }

  test("PATH is read after whatever the startup files print") {
    HostShell.pathIn("Welcome!\nPATH=/old\nHOME=/h\nPATH=/a:/b\n") shouldBe Some("/a:/b")
    HostShell.pathIn("nothing") shouldBe None
  }

  test("find every process below a program, and none beside it") {
    val ps = "  10 1\n  11 10\n  12 11\n  13 10\n  20 1\n  21 20\n"
    HostShell.descendantsIn(ps, 10).sorted shouldBe Seq(11, 12, 13)
    HostShell.descendantsIn(ps, 12) shouldBe Seq.empty
  }

end AgentCommandTest
