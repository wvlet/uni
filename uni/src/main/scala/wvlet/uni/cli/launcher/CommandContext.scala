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

/**
  * Where a command is in the command tree, for its help and error messages
  *
  * @param root
  *   The command that the execution started from
  * @param path
  *   The names that lead to the command
  * @param sharedOptions
  *   The option objects that the parent commands were created with, by the full name of their class
  */
private[launcher] case class CommandContext(
    config: LauncherConfig,
    root: CommandLauncher,
    path: Seq[String],
    sharedOptions: Map[String, Any] = Map.empty
):
  def child(name: String): CommandContext = copy(path = path :+ name)

  /**
    * The whole command as the user types it, e.g., "wvlet server job"
    */
  def commandLine: String = commandLine(path)

  private def commandLine(path: Seq[String]): String =
    (Seq(config.programName).filter(_.nonEmpty) ++ path).mkString(" ")

  def helpName: String =
    if commandLine.isEmpty then
      "command"
    else
      commandLine

  def unknownCommand(name: String, siblings: Seq[String]): UnknownCommandException =
    val message =
      // The suggested commands can be typed as they are only when the program name is known
      if config.programName.isEmpty then
        s"Unknown command: ${name}"
      else
        val suggestions =
          NameSuggestion.closest(name, siblings).map(path :+ _).toSeq match
            case Nil =>
              sameNameElsewhere(name)
            case found =>
              found
        s"Unknown command: ${commandLine} ${name}" + hint(suggestions.map(commandLine(_))) +
          seeHelp("lists the commands")
    UnknownCommandException(message, path, name)

  def unknownArgument(args: Seq[String], options: Seq[CLOption]): UnknownArgumentException =
    val command                      = commandLine
    val prefixes                     = options.flatMap(_.prefixes)
    def name(option: String): String = option.takeWhile(c => c != '=' && c != ':')
    args.find(_.startsWith("-")) match
      // The parser leaves an option with an empty value, as in --region=
      case Some(option) if prefixes.contains(name(option)) =>
        UnknownArgumentException(
          s"Option ${name(option)} requires a value." + seeHelp("lists the options"),
          path,
          name(option)
        )
      case Some(option) =>
        val typed = name(option)
        // The value may be a secret, also when it follows a short option, as in -psecret
        val shown =
          if typed.startsWith("--") || typed.length <= 2 then
            typed
          else
            s"${typed.take(2)}..."
        val suggestion = NameSuggestion.closestOption(typed, prefixes)
        UnknownArgumentException(
          s"Unknown option: ${s"${command} ${shown}".trim}" + hint(suggestion.toSeq) +
            seeHelp("lists the options"),
          path,
          shown
        )
      case None =>
        val target =
          if command.isEmpty then
            ""
          else
            s" of ${command}"
        UnknownArgumentException(
          s"Unexpected argument${target}: ${args.head}." + seeHelp("shows the arguments"),
          path,
          args.head
        )
    end match

  end unknownArgument

  /**
    * Commands of other groups with this name, unless it is a common one such as `list`
    */
  private def sameNameElsewhere(name: String): Seq[Seq[String]] =
    val all  = root.commandPaths(root.rootPath)
    val same =
      all.filter(_.last == name) match
        case Nil =>
          NameSuggestion
            .closest(name, all.map(_.last).distinct)
            .toSeq
            .flatMap(n => all.filter(_.last == n))
        case found =>
          found
    if same.size <= 2 then
      same
    else
      Nil

  private def hint(suggestions: Seq[String]): String =
    if suggestions.isEmpty then
      "."
    else
      s". Did you mean ${suggestions.map(s => s"`${s}`").mkString(" or ")}?"

  private def seeHelp(what: String): String = config
    .helpPrefixes
    .find(_.startsWith("--"))
    .orElse(config.helpPrefixes.headOption)
    .map(help => s" `${s"${commandLine} ${help}".trim}` ${what}")
    .getOrElse("")

end CommandContext
