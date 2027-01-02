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

import wvlet.uni.surface.{MethodSurface, Surface}

/**
  * Configuration for the launcher
  *
  * @param showHelpOnNoArgs
  *   Show the help when the command line names no command, also after options
  * @param programName
  *   The name that starts the command line, for help and error messages
  * @param rejectUnknownArgs
  *   Fail before running a command when it doesn't take one of the options or arguments. They are
  *   ignored otherwise
  */
case class LauncherConfig(
    helpPrinter: HelpPrinter = HelpPrinter.default,
    helpPrefixes: Seq[String] = Seq("-h", "--help"),
    showHelpOnNoArgs: Boolean = true,
    programName: String = "",
    rejectUnknownArgs: Boolean = false
):
  def withHelpPrinter(printer: HelpPrinter): LauncherConfig = copy(helpPrinter = printer)

  def withHelpPrefixes(prefixes: Seq[String]): LauncherConfig = copy(helpPrefixes = prefixes)

  def withShowHelpOnNoArgs(show: Boolean): LauncherConfig = copy(showHelpOnNoArgs = show)

  def withProgramName(name: String): LauncherConfig = copy(programName = name)

  def withRejectUnknownArgs(reject: Boolean): LauncherConfig = copy(rejectUnknownArgs = reject)

/**
  * Main entry point for CLI command execution
  */
case class Launcher(config: LauncherConfig, private[launcher] val mainLauncher: CommandLauncher):
  /**
    * Print the help message for the main command
    */
  def printHelp: Unit = mainLauncher.printHelp(config)

  /**
    * Execute with a command line string
    */
  def execute(argLine: String): LauncherResult = execute(CommandLineTokenizer.tokenize(argLine))

  /**
    * Execute with an array of arguments
    */
  def execute(args: Array[String]): LauncherResult = mainLauncher.execute(config, args.toSeq)

  /**
    * Execute with a sequence of arguments
    */
  def execute(args: Seq[String]): LauncherResult = mainLauncher.execute(config, args)

  /**
    * Add a sub-command module
    *
    * @param category
    *   Title above the module in the help, if any
    */
  inline def addModule[M](name: String, description: String, category: String = ""): Launcher =
    addModule(CommandLauncher.of[M](name, description, category))

  /**
    * Add a sub-command module made by `CommandLauncher.of`, which can have modules of its own
    */
  def addModule(module: CommandLauncher): Launcher = copy(mainLauncher =
    mainLauncher.addModule(module)
  )

  /**
    * Update configuration
    */
  def withConfig(config: LauncherConfig): Launcher = copy(config = config)

  def withHelpPrinter(printer: HelpPrinter): Launcher = copy(config =
    config.withHelpPrinter(printer)
  )

  def withHelpPrefixes(prefixes: Seq[String]): Launcher = copy(config =
    config.withHelpPrefixes(prefixes)
  )

  def withShowHelpOnNoArgs(show: Boolean): Launcher = copy(config =
    config.withShowHelpOnNoArgs(show)
  )

  def withProgramName(name: String): Launcher = copy(config = config.withProgramName(name))

  def withRejectUnknownArgs(reject: Boolean): Launcher = copy(config =
    config.withRejectUnknownArgs(reject)
  )

end Launcher

object Launcher:
  /**
    * Create a launcher for the given command class
    */
  inline def of[A]: Launcher = Launcher(LauncherConfig(), CommandLauncher.of[A]("", ""))

  /**
    * Execute a command and return the instance
    */
  inline def execute[A](argLine: String): A = execute[A](CommandLineTokenizer.tokenize(argLine))

  /**
    * Execute a command and return the instance
    */
  inline def execute[A](args: Array[String]): A =
    val result = of[A].execute(args)
    if result.showedHelp then
      null.asInstanceOf[A]
    else
      result.instance.asInstanceOf[A]

  /**
    * Create a CommandLauncher from Surface
    */
  private[launcher] def newCommandLauncherFromSurface(
      surface: Surface,
      methods: Seq[MethodSurface],
      name: String,
      description: String,
      category: String
  ): CommandLauncher =
    // Get the class-level command annotation info if present
    val (desc, usage, isDefault, annotatedCategory) = surface
      .findAnnotation("command")
      .map { annot =>
        (
          // An explicit description given to addModule takes precedence over the annotation
          if description.nonEmpty then
            description
          else
            annot.getAs[String]("description").getOrElse("")
          ,
          annot.getAs[String]("usage").getOrElse(""),
          annot.getAs[Boolean]("isDefault").getOrElse(false),
          annot.getAs[String]("category").getOrElse("")
        )
      }
      .getOrElse((description, "", false, ""))

    val cmdInfo = CommandInfo(
      name = name,
      description = desc,
      usage = usage,
      isDefault = isDefault,
      category =
        if category.nonEmpty then
          category
        else
          annotatedCategory
    )

    val schema = ClassOptionSchema(surface)

    CommandLauncher(
      info = cmdInfo,
      surface = surface,
      schema = schema,
      methods = methods,
      subCommands = Seq.empty
    )

  end newCommandLauncherFromSurface

end Launcher
