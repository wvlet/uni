package example.api

import wvlet.uni.weaver.Weaver

/** What a session runs. The renderer names a kind; only the main process builds the command. */
enum AgentKind(val label: String, val program: Option[String]) derives Weaver:
  case ClaudeCode extends AgentKind("Claude Code", Some("claude"))
  case Codex      extends AgentKind("Codex", Some("codex"))
  case Shell      extends AgentKind("Shell", None)

/** A kind of session, and whether its program was found on this machine. */
case class AgentProgram(kind: AgentKind, installed: Boolean) derives Weaver

/**
  * A saved session.
  *
  * @param conversationId
  *   the Claude Code conversation that Resume continues, chosen by the harness at launch
  * @param hasRun
  *   true once the program started, so there may be something to resume
  */
case class AgentSession(
    id: String,
    kind: AgentKind,
    folder: String,
    createdAt: Long,
    conversationId: Option[String] = None,
    hasRun: Boolean = false
) derives Weaver:
  def folderName: String = folder.split("[/\\\\]").filter(_.nonEmpty).lastOption.getOrElse(folder)

  def canResume: Boolean =
    kind match
      case AgentKind.ClaudeCode =>
        conversationId.isDefined
      case AgentKind.Codex =>
        hasRun
      case AgentKind.Shell =>
        false

enum SessionStatus derives Weaver:
  case Stopped
  case Running
  case Exited

/**
  * A session as one window sees it.
  *
  * @param elsewhere
  *   true when another window runs it, so this window can't open it
  * @param bridged
  *   true while it runs with access to the harness UI through the agent bridge
  * @param error
  *   why the last start failed
  */
case class SessionInfo(
    session: AgentSession,
    status: SessionStatus,
    exitCode: Option[Int] = None,
    elsewhere: Boolean = false,
    bridged: Boolean = false,
    error: Option[String] = None
) derives Weaver:
  def id: String         = session.id
  def isRunning: Boolean = status == SessionStatus.Running

/** The answer to a request for the session list. */
case class SessionList(sessions: Seq[SessionInfo] = Seq.empty) derives Weaver

/** The programs a new session can run. */
case class ProgramList(programs: Seq[AgentProgram] = Seq.empty) derives Weaver

/** The folders to offer for a new session, latest first. */
case class FolderChoices(recent: Seq[String] = Seq.empty, home: Option[String] = None)
    derives Weaver

/**
  * The folders inside `folder`, by name.
  *
  * @param error
  *   why it could not be read
  */
case class FolderList(
    folder: String,
    parent: Option[String] = None,
    names: Seq[String] = Seq.empty,
    error: Option[String] = None
) derives Weaver
