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

import wvlet.uni.surface.{MethodSurface, Parameter, Surface}

/**
  * Information about a command
  *
  * @param category
  *   Title above this command in the help of its parent command
  */
case class CommandInfo(
    name: String,
    description: String,
    usage: String,
    isDefault: Boolean,
    category: String = ""
)

/**
  * Result of executing a command
  */
case class LauncherResult(
    instance: Any,
    executedMethod: Option[(MethodSurface, Any)],
    showedHelp: Boolean
)

/**
  * The values to create a command's options from
  *
  * @param sharedOptions
  *   The option objects of the parent commands, by the full name of their class. They take
  *   precedence, since the parents have already read these options from the command line
  */
private[launcher] case class CommandValues(
    optionValues: Map[String, Seq[String]],
    sharedOptions: Map[String, Any]
)

/**
  * Wraps a single command with its options and sub-commands
  */
class CommandLauncher(
    val info: CommandInfo,
    val surface: Surface,
    val schema: OptionSchema,
    val methods: Seq[MethodSurface],
    val subCommands: Seq[CommandLauncher]
):
  /**
    * Add a sub-command module
    *
    * @param category
    *   Title above the module in the help, if any
    */
  inline def addModule[M](
      name: String,
      description: String,
      category: String = ""
  ): CommandLauncher = addModule(CommandLauncher.of[M](name, description, category))

  /**
    * Add a sub-command module, which can have modules of its own
    */
  def addModule(module: CommandLauncher): CommandLauncher = CommandLauncher(
    info,
    surface,
    schema,
    methods,
    subCommands :+ module
  )

  /**
    * Execute the command with the given arguments
    */
  def execute(config: LauncherConfig, args: Seq[String]): LauncherResult =
    val context = CommandContext(config, this, rootPath)
    if config.rejectUnknownArgs then
      checkArgs(context, args, Nil)
    execute(context, args)

  private[launcher] def rootPath: Seq[String] = Seq(info.name).filter(_.nonEmpty)

  /**
    * The names that lead to each command below this one
    */
  private[launcher] def commandPaths(path: Seq[String]): Seq[Seq[String]] =
    subCommands.flatMap { s =>
      val subPath = path :+ s.info.name
      subPath +: s.commandPaths(subPath)
    } ++ getMethodCommands.map(path :+ _.name)

  private def parse(config: LauncherConfig, args: Seq[String]): ParseResult = OptionParser(schema)
    .parse(
      args.toArray,
      config.helpPrefixes,
      deferHelpAfterCommand = subCommands.nonEmpty || hasMethodCommands
    )

  /**
    * The sub-command name in the arguments left by the options of this command, and the rest
    */
  private def splitCommand(unusedArguments: Seq[String]): (Option[String], Seq[String]) =
    unusedArguments match
      case head +: tail if !head.startsWith("-") =>
        (Some(head), tail)
      case _ =>
        (None, unusedArguments)

  /**
    * Fail when this command or the sub-command to run doesn't take one of the arguments
    *
    * @param parentOptions
    *   Options that the parent commands take, also after the name of this command
    */
  private def checkArgs(
      context: CommandContext,
      args: Seq[String],
      parentOptions: Seq[CLOption]
  ): Unit =
    val knownOptions = parentOptions ++ schema.options
    val helpPrefixes = context.config.helpPrefixes
    val parsed       = parse(context.config, args)

    def reject(unused: Seq[String], context: CommandContext, options: Seq[CLOption]): Unit =
      // `--` separates options from arguments by convention
      val unknown = unused.filter(_ != "--")
      if unknown.nonEmpty then
        throw context.unknownArgument(unknown, options)

    def checkMethod(context: CommandContext, method: MethodSurface, args: Seq[String]): Unit =
      val methodSchema = MethodOptionSchema(method)
      reject(
        OptionParser(methodSchema).parse(args.toArray, helpPrefixes).unusedArguments,
        context,
        knownOptions ++ methodSchema.options
      )

    if !parsed.showHelp && !parsed.unusedArguments.exists(helpPrefixes.contains) then
      splitCommand(parsed.unusedArguments) match
        case (Some(name), rest) if subCommands.nonEmpty || hasMethodCommands =>
          findSubCommand(name) match
            case Some(subLauncher) =>
              subLauncher.checkArgs(context.child(name), rest, knownOptions)
            case None =>
              // An unknown command fails when it is executed
              findMethodCommand(name).foreach(checkMethod(context.child(name), _, rest))
        case (_, rest) =>
          findDefaultMethodCommand() match
            case Some(method) =>
              checkMethod(context, method, rest)
            case None =>
              reject(parsed.unusedArguments, context, knownOptions)

  end checkArgs

  private def execute(context: CommandContext, args: Seq[String]): LauncherResult =
    val config                          = context.config
    val parseResult                     = parse(config, args)
    val (subCommandName, remainingArgs) = splitCommand(parseResult.unusedArguments)

    // A help flag after the sub-command name is left for the sub-command to show
    val deferredHelp  = remainingArgs.exists(config.helpPrefixes.contains)
    val isKnownTarget = subCommandName.exists(n =>
      findSubCommand(n).isDefined || findMethodCommand(n).isDefined
    )
    if parseResult.showHelp || (deferredHelp && !isKnownTarget) then
      printHelp(context)
      return LauncherResult(null, None, showedHelp = true)

    // Skip building the instance when only help will be shown, as required options may be missing
    val (instance, sharedOptions) =
      if deferredHelp then
        (null, context.sharedOptions)
      else
        buildInstance(context, parseResult)

    subCommandName match
      case Some(cmdName) =>
        // Find matching sub-command
        findSubCommand(cmdName) match
          case Some(subLauncher) =>
            val subResult = subLauncher.execute(
              context.child(cmdName).copy(sharedOptions = sharedOptions),
              remainingArgs
            )
            LauncherResult(instance, subResult.executedMethod, subResult.showedHelp)
          case None =>
            // Check for method command
            findMethodCommand(cmdName) match
              case Some(method) =>
                val methodResult = executeMethod(
                  context.child(cmdName),
                  instance,
                  method,
                  remainingArgs
                )
                methodResult
              case None =>
                throw context.unknownCommand(cmdName, commandNames)

      case None =>
        // No sub-command specified
        // Check for default method command
        findDefaultMethodCommand() match
          case Some(method) =>
            executeMethod(context.child(method.name), instance, method, remainingArgs)
          case None =>
            if subCommands.nonEmpty || hasMethodCommands then
              // Show help if no command specified but commands are available
              if config.showHelpOnNoArgs && !hasParsedArgument(parseResult) then
                printHelp(context)
                LauncherResult(instance, None, showedHelp = true)
              else
                LauncherResult(instance, None, showedHelp = false)
            else
              LauncherResult(instance, None, showedHelp = false)
    end match

  end execute

  /**
    * Whether the command line has a positional argument of this command itself
    */
  private def hasParsedArgument(parseResult: ParseResult): Boolean = schema
    .arguments
    .flatMap(_.param)
    .exists(p => parseResult.optionValues.contains(p.name))

  /**
    * Execute a method command
    */
  private def executeMethod(
      context: CommandContext,
      instance: Any,
      method: MethodSurface,
      args: Seq[String]
  ): LauncherResult =
    val methodSchema = MethodOptionSchema(method)
    // The outer command schema parses first and consumes its known prefixes from the args.
    // If the method schema reuses any of those prefixes (likely when a nested config and the
    // command class both expose --host etc.), the user's value would silently bind to the outer
    // class. Reject this configuration up front rather than misroute the input.
    val outerPrefixes = schema.options.flatMap(_.prefixes).toSet
    val collisions    = methodSchema.options.flatMap(_.prefixes).filter(outerPrefixes).distinct
    if collisions.nonEmpty then
      throw IllegalArgumentException(
        s"Option prefixes ${collisions.mkString(", ")} on command '${method.name}' are already " +
          s"declared on the enclosing command and would be intercepted by the outer parse."
      )
    val parser      = OptionParser(methodSchema)
    val parseResult = parser.parse(args.toArray, context.config.helpPrefixes)

    if parseResult.showHelp then
      printMethodHelp(context, method, methodSchema)
      return LauncherResult(instance, Some((method, null)), showedHelp = true)

    val values     = CommandValues(parseResult.optionValues, context.sharedOptions)
    val methodArgs = buildMethodArgs(method, instance, values)
    val result     = method.call(instance, methodArgs*)
    LauncherResult(instance, Some((method, result)), showedHelp = false)

  /**
    * Build an instance of the command class from parsed values, and the option objects to share
    * with its modules
    */
  private def buildInstance(
      context: CommandContext,
      parseResult: ParseResult
  ): (Any, Map[String, Any]) =
    val values = CommandValues(parseResult.optionValues, context.sharedOptions)
    val args   = surface.params.map(p => resolveOne(p, p.getDefaultValue, values, "parameter"))
    (newInstance(surface, args), context.sharedOptions ++ optionObjects(surface.params.zip(args)))

  /**
    * The objects of option classes in the given parameters, also those nested in others
    */
  private def optionObjects(params: Seq[(Parameter, Any)]): Map[String, Any] =
    params
      .collect {
        case (p, obj) if obj != null && isUnannotatedNested(p) =>
          optionObjects(p.surface.params.map(inner => inner -> inner.get(obj))) +
            (p.surface.fullName -> obj)
      }
      .foldLeft(Map.empty[String, Any])(_ ++ _)

  private def newInstance(surf: Surface, args: Seq[Any]): Any =
    surf.objectFactory match
      case Some(factory) =>
        factory.newInstance(args)
      case None =>
        throw IllegalStateException(s"Cannot create instance of ${surf.fullName}")

  /**
    * Recursively build an instance from a surface
    */
  private def buildInstanceFromSurface(surf: Surface, values: CommandValues): Any = newInstance(
    surf,
    surf.params.map(p => resolveOne(p, p.getDefaultValue, values, "parameter"))
  )

  /**
    * Build method arguments from parsed values. `instance` is the method's owner, needed to read
    * Scala 3 method-parameter defaults (which live as accessors on the owner class). Falls back to
    * the compile-time `getDefaultValue` for surfaces that don't synthesize a runtime accessor (e.g.
    * inherited/trait methods).
    */
  private def buildMethodArgs(
      method: MethodSurface,
      instance: Any,
      values: CommandValues
  ): Seq[Any] = method
    .args
    .map { p =>
      val default = p.getMethodArgDefaultValue(instance).orElse(p.getDefaultValue)
      resolveOne(p, default, values, "argument")
    }

  private def resolveOne(
      p: Parameter,
      defaultValue: => Option[Any],
      values: CommandValues,
      kind: String
  ): Any =
    if isUnannotatedNested(p) then
      buildNestedInstance(p.surface, defaultValue, values)
    else
      resolveParamValue(p, defaultValue, values, kind)

  private def isUnannotatedNested(p: Parameter): Boolean =
    isNestedConfigClass(p.surface) && p.findAnnotation("option").isEmpty &&
      p.findAnnotation("argument").isEmpty

  /**
    * Build a nested config-class instance, honoring the outer parameter default. When some inner
    * fields were parsed, the parsed values override the corresponding fields of the default object
    * so partial overrides preserve unrelated default fields.
    */
  private def buildNestedInstance(
      surf: Surface,
      defaultValue: Option[Any],
      values: CommandValues
  ): Any = values
    .sharedOptions
    .getOrElse(surf.fullName, buildOwnNestedInstance(surf, defaultValue, values))

  private def buildOwnNestedInstance(
      surf: Surface,
      defaultValue: Option[Any],
      values: CommandValues
  ): Any =
    defaultValue match
      case Some(default) if !hasParsedInnerValue(surf, values) =>
        default
      case Some(default) =>
        mergeWithDefault(surf, default, values)
      case None =>
        buildInstanceFromSurface(surf, values)

  // Read a field from the default object, falling back to the param's own declared default when
  // the surface lacks a readable accessor (e.g. plain non-case classes whose constructor params
  // aren't exposed as fields). `Parameter.get` returns null in that case; we don't want to
  // silently smuggle null into the rebuilt instance.
  private def readFromDefault(p: Parameter, default: Any): Any =
    val v = p.get(default)
    if v == null then
      p.getDefaultValue.getOrElse(getDefaultForType(p.surface))
    else
      v

  private def mergeWithDefault(surf: Surface, default: Any, values: CommandValues): Any =
    surf.objectFactory match
      case Some(factory) =>
        val args = surf
          .params
          .map { p =>
            if isUnannotatedNested(p) then
              buildNestedInstance(p.surface, Option(p.get(default)), values)
            else
              values.optionValues.get(p.name) match
                case Some(parsed) =>
                  convertValue(p.surface, parsed)
                case None =>
                  readFromDefault(p, default)
          }
        factory.newInstance(args)
      case None =>
        throw IllegalStateException(s"Cannot create instance of ${surf.fullName}")

  private def hasParsedInnerValue(surf: Surface, values: CommandValues): Boolean = surf
    .params
    .exists { p =>
      if isUnannotatedNested(p) then
        values.sharedOptions.contains(p.surface.fullName) || hasParsedInnerValue(p.surface, values)
      else
        values.optionValues.contains(p.name)
    }

  private def resolveParamValue(
      p: Parameter,
      defaultValue: Option[Any],
      values: CommandValues,
      kind: String
  ): Any =
    values.optionValues.get(p.name) match
      case Some(parsed) =>
        convertValue(p.surface, parsed)
      case None =>
        defaultValue.getOrElse {
          if p.isRequired then
            throw IllegalArgumentException(s"Missing required ${kind}: ${p.name}")
          else
            getDefaultForType(p.surface)
        }

  /**
    * Convert string values to the target type
    */
  private def convertValue(targetSurface: Surface, values: Seq[String]): Any =
    import wvlet.uni.surface.Primitive

    val innerSurface =
      if targetSurface.isOption then
        targetSurface.typeArgs.headOption.getOrElse(targetSurface)
      else
        targetSurface

    def convertSingle(value: String, surface: Surface): Any =
      surface match
        case Primitive.String =>
          value
        case Primitive.Int =>
          value.toInt
        case Primitive.Long =>
          value.toLong
        case Primitive.Float =>
          value.toFloat
        case Primitive.Double =>
          value.toDouble
        case Primitive.Boolean =>
          value.toBoolean
        case Primitive.Short =>
          value.toShort
        case Primitive.Byte =>
          value.toByte
        case Primitive.Char =>
          value.headOption.getOrElse('\u0000')
        case _ if surface.fullName == KeyValue.SurfaceName =>
          KeyValue.parse(value)
        case _ =>
          // Try to use string as-is for unknown types
          value

    if targetSurface.isOption then
      if values.isEmpty then
        None
      else
        Some(convertSingle(values.head, innerSurface))
    else if targetSurface.isSeq then
      val elemSurface = targetSurface.typeArgs.headOption.getOrElse(Primitive.String)
      values.map(v => convertSingle(v, elemSurface)).toList
    else if targetSurface.isArray then
      val elemSurface = targetSurface.typeArgs.headOption.getOrElse(Primitive.String)
      val converted   = values.map(v => convertSingle(v, elemSurface))
      // Create a properly typed array using reflection to avoid ClassCastException
      val arr = java.lang.reflect.Array.newInstance(elemSurface.rawType, converted.size)
      converted
        .zipWithIndex
        .foreach { case (v, i) =>
          java.lang.reflect.Array.set(arr, i, v)
        }
      arr
    else if values.nonEmpty then
      convertSingle(values.head, targetSurface)
    else
      getDefaultForType(targetSurface)

  end convertValue

  /**
    * Get default value for a type
    */
  private def getDefaultForType(surface: Surface): Any =
    import wvlet.uni.surface.Primitive

    surface match
      case Primitive.String =>
        ""
      case Primitive.Int =>
        0
      case Primitive.Long =>
        0L
      case Primitive.Float =>
        0.0f
      case Primitive.Double =>
        0.0
      case Primitive.Boolean =>
        false
      case Primitive.Short =>
        0.toShort
      case Primitive.Byte =>
        0.toByte
      case Primitive.Char =>
        '\u0000'
      case _ if surface.isOption =>
        None
      case _ if surface.isSeq =>
        Nil
      case _ if surface.isArray =>
        val elemType = surface.typeArgs.headOption.getOrElse(wvlet.uni.surface.AnyRefSurface)
        java.lang.reflect.Array.newInstance(elemType.rawType, 0)
      case _ =>
        null

  end getDefaultForType

  /**
    * Print help message for this command
    */
  def printHelp(config: LauncherConfig): Unit = printHelp(CommandContext(config, this, rootPath))

  private def printHelp(context: CommandContext): Unit = println(
    context
      .config
      .helpPrinter
      .render(
        CommandHelp(
          commandName = context.helpName,
          description = info.description,
          usage = Option(info.usage).filter(_.nonEmpty),
          options = schema.options,
          arguments = schema.arguments,
          categories = commandCategories
        )
      )
  )

  /**
    * The sub-commands by category: the categories of methods only, those of modules in the order
    * they were added, and then the commands without a category
    */
  private def commandCategories: Seq[CommandCategory] =
    val ofModules = subCommands.map(s => s.info.category -> (s.info.name, s.info.description))
    val ofMethods = getMethodCommands.map(m =>
      getMethodCategory(m) -> (m.name, getMethodDescription(m))
    )
    val moduleCategories = ofModules.map(_._1).distinct
    val methodCategories = ofMethods.map(_._1).distinct.filterNot(moduleCategories.contains)
    val named            = (methodCategories ++ moduleCategories).filter(_.nonEmpty)

    def commandsOf(category: String, commands: Seq[(String, (String, String))]) = commands.collect {
      case (`category`, command) =>
        command
    }
    (
      named.map(c => CommandCategory(c, commandsOf(c, ofMethods ++ ofModules))) :+
        CommandCategory("", commandsOf("", ofModules ++ ofMethods))
    ).filter(_.commands.nonEmpty)

  /**
    * Print help message for a method command
    */
  private def printMethodHelp(
      context: CommandContext,
      method: MethodSurface,
      methodSchema: MethodOptionSchema
  ): Unit = println(
    context
      .config
      .helpPrinter
      .render(
        CommandHelp(
          commandName = context.helpName,
          description = getMethodDescription(method),
          usage = getMethodUsage(method),
          options = methodSchema.options,
          arguments = methodSchema.arguments,
          categories = Nil
        )
      )
  )

  private def commandNames: Seq[String] =
    subCommands.map(_.info.name) ++ getMethodCommands.map(_.name)

  private def findSubCommand(name: String): Option[CommandLauncher] = subCommands.find(
    _.info.name == name
  )

  private def findMethodCommand(name: String): Option[MethodSurface] = methods.find(m =>
    m.name == name && m.hasAnnotation("command")
  )

  private def findDefaultMethodCommand(): Option[MethodSurface] = methods.find { m =>
    m.findAnnotation("command")
      .exists { annot =>
        annot.getAs[Boolean]("isDefault").getOrElse(false)
      }
  }

  private def hasMethodCommands: Boolean = methods.exists(_.hasAnnotation("command"))

  private def getMethodCommands: Seq[MethodSurface] = methods.filter(_.hasAnnotation("command"))

  private def getMethodDescription(method: MethodSurface): String = method
    .findAnnotation("command")
    .flatMap(_.getAs[String]("description"))
    .getOrElse("")

  private def getMethodCategory(method: MethodSurface): String = method
    .findAnnotation("command")
    .flatMap(_.getAs[String]("category"))
    .getOrElse("")

  private def getMethodUsage(method: MethodSurface): Option[String] = method
    .findAnnotation("command")
    .flatMap(_.getAs[String]("usage"))
    .filter(_.nonEmpty)

end CommandLauncher

object CommandLauncher:
  /**
    * Create a sub-command module from the `@command` methods of `M`, to add to a `Launcher` or to
    * another module with `addModule`
    *
    * @param category
    *   Title above the module in the help of its parent command, if any
    */
  inline def of[M](name: String, description: String, category: String = ""): CommandLauncher =
    Launcher.newCommandLauncherFromSurface(
      Surface.of[M],
      Surface.methodsOf[M],
      name,
      description,
      category
    )
