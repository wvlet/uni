package example.server

import example.api.AgentKind

/** Where a session reaches the agent bridge, and the token that identifies the session to it. */
case class BridgeAccess(url: String, token: String)

/** A program to start in a pty: the file, its arguments, and extra environment variables. */
case class LaunchCommand(file: String, args: Seq[String], env: Map[String, String] = Map.empty)

/** How a CLI session starts: a new conversation, or the one it had before. */
enum Launch:
  /** `conversationId` names the new conversation, for the CLIs that accept an id. */
  case Fresh(conversationId: String)
  case Resume(conversationId: Option[String])

/**
  * Builds the command lines of Claude Code and Codex. No flag here skips a CLI's own permission
  * prompts, and the bridge token travels in an environment variable, because any user of the
  * machine can read a command line.
  */
object AgentCommand:
  /** The environment variable that carries the bridge token to the CLI. */
  val TokenVariable = "UNI_HARNESS_MCP_TOKEN"

  /** The CLI's own arguments. */
  def arguments(kind: AgentKind, launch: Launch, bridge: Option[BridgeAccess]): Seq[String] =
    kind match
      case AgentKind.ClaudeCode =>
        // `--mcp-config` takes several values, so another option must follow it
        val mcp = bridge
          .toSeq
          .flatMap { b =>
            Seq(
              "--mcp-config",
              s"""{"mcpServers":{"uni-harness":{"type":"http","url":"${b
                  .url}","headers":{"Authorization":"Bearer $${${TokenVariable}}"}}}}"""
            )
          }
        val conversation =
          launch match
            case Launch.Fresh(id) =>
              Seq("--session-id", id)
            case Launch.Resume(Some(id)) =>
              Seq("--resume", id)
            case Launch.Resume(None) =>
              Seq("--resume")
        mcp ++ conversation
      case AgentKind.Codex =>
        val mcp = bridge
          .toSeq
          .flatMap { b =>
            Seq(
              "-c",
              s"""mcp_servers.uni-harness.url="${b.url}"""",
              "-c",
              s"""mcp_servers.uni-harness.bearer_token_env_var="${TokenVariable}""""
            )
          }
        val conversation =
          launch match
            case Launch.Fresh(_) =>
              Seq.empty
            case Launch.Resume(_) =>
              Seq("resume")
        mcp ++ conversation
      case AgentKind.Shell =>
        Seq.empty

  /**
    * Run `program` from `shell`, started as a login and interactive shell, so the user's startup
    * files set `PATH` and other variables as in their own terminal. The shell replaces itself with
    * the program, so the pty reports the program's exit code. Windows has no such shell.
    */
  def inLoginShell(
      shell: String,
      isWindows: Boolean,
      program: String,
      args: Seq[String],
      env: Map[String, String] = Map.empty
  ): LaunchCommand =
    if isWindows then
      // npm installs CLIs as .cmd files, which only cmd.exe runs
      // Without the variable, cmd.exe would first run a file of that name in the project folder
      LaunchCommand(
        "cmd.exe",
        Seq("/d", "/c", program) ++ args,
        env + ("NoDefaultCurrentDirectoryInExePath" -> "1")
      )
    else
      ShellIntegration.shellName(shell) match
        case "zsh" | "bash" =>
          LaunchCommand(shell, Seq("-l", "-i", "-c", "exec \"$0\" \"$@\"", program) ++ args, env)
        case "fish" =>
          LaunchCommand(shell, Seq("-l", "-i", "-c", "exec $argv", program) ++ args, env)
        case _ =>
          // Shells with another syntax: a POSIX login shell still reads ~/.profile
          LaunchCommand("/bin/sh", Seq("-l", "-c", "exec \"$0\" \"$@\"", program) ++ args, env)

  def forSession(
      kind: AgentKind,
      launch: Launch,
      bridge: Option[BridgeAccess],
      shell: String,
      isWindows: Boolean
  ): LaunchCommand =
    kind.program match
      case Some(program) =>
        inLoginShell(
          shell,
          isWindows,
          program,
          arguments(kind, launch, bridge),
          bridge.map(b => TokenVariable -> b.token).toMap
        )
      case None =>
        LaunchCommand(shell, Seq.empty)

end AgentCommand
