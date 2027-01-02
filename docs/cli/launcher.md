# Command launcher

`Launcher` parses command-line arguments into a case class or into command methods. You describe
the options with annotations.

## Parse options into a case class

```scala
import wvlet.uni.cli.launcher.*

case class MyApp(
  @option(prefix = "-n,--name", description = "User name")
  name: String = "world",
  @option(prefix = "-c,--count", description = "Repeat count")
  count: Int = 1,
  @option(prefix = "-v,--verbose", description = "Enable verbose output")
  verbose: Boolean = false
)

// Parse command-line arguments. The result is null when --help showed the help
val app = Launcher.execute[MyApp](args)
if app != null then
  println(s"Hello, ${app.name}! (${app.count} times)")
```

Command line:
```bash
$ myapp --name Alice --count 3
Hello, Alice! (3 times)

$ myapp -n Bob -c 2 -v
Hello, Bob! (2 times)
```

## Annotations

### @option

`@option` marks a named option, as in the example above. `prefix` lists the short and long names.

### @argument

`@argument` marks a positional argument:

```scala
case class FileApp(
  @option(prefix = "-v,--verbose", description = "Verbose")
  verbose: Boolean = false,
  @argument(name = "file", description = "Input file")
  file: String = ""
)
```

```bash
$ app --verbose input.txt
```

### @command

`@command` marks a command class and its sub-command methods:

```scala
@command(description = "Git-like CLI")
class GitCommand(
  @option(prefix = "-v,--verbose", description = "Verbose")
  verbose: Boolean = false
):
  @command(description = "Initialize repository")
  def init(
    @argument(name = "dir", description = "Directory")
    dir: String = "."
  ): String = s"init ${dir}"

  @command(description = "Clone repository")
  def clone(
    @argument(name = "url", description = "Repository URL")
    url: String,
    @option(prefix = "--depth", description = "Clone depth")
    depth: Option[Int] = None
  ): String = s"clone ${url}"

  @command(isDefault = true)
  def help(): String = "show help"
```

```bash
$ git init myrepo
$ git clone https://example.com/repo --depth 1
```

On the class, `description` appears under the usage line of the top-level help. `usage` replaces the generated usage line:

```scala
@command(description = "Git-like CLI", usage = "git [options] <command>")
class GitTool:
  @command(description = "Show the status")
  def status(): String = "clean"
```

## Command modules

To group commands, such as `app server start`, write a class for each group and add it with
`addModule`. A module can have modules of its own:

```scala
case class CommonOptions(
  @option(prefix = "-l,--loglevel", description = "Log level")
  logLevel: String = "info"
)

class App(opts: CommonOptions):
  @command(description = "Run a query", category = "Query")
  def run(@argument(name = "query") query: String): Unit = println(query)

class ServerCommand:
  @command(description = "Start a server")
  def start(): Unit = println("started")

class JobCommand(opts: CommonOptions):
  @command(description = "List jobs")
  def list(): Unit = println(s"log level: ${opts.logLevel}")

class PluginCommand:
  @command(description = "List plugins")
  def list(): Unit = println("no plugins")

val server = CommandLauncher.of[ServerCommand]("server", "Work with a server", category = "Server")
  .addModule[JobCommand]("job", "Manage jobs")

val cli = Launcher.of[App]
  .withProgramName("app")
  .addModule(server)
  .addModule[PluginCommand]("plugin", "Manage plugins")
```

```bash
$ app server start
$ app server job list
```

### Share global options

Put the options in a case class, and take it as a constructor parameter of the main class and of
each module that needs it. It can also be a parameter of a module's method, or a field of another
options class. All of them get the same object, wherever the options are on the command
line:

```bash
$ app -l debug server job list
$ app server job list -l debug
```

### Categories

A category is a title above commands in the help. Give it to a module in `addModule` or
`CommandLauncher.of`, and to a method in `@command`. Commands without a category come last, under
`[commands]`:

```
$ app
usage: app [options] <command>

[options]
  -h, --help       Display this help message
  -l, --loglevel   Log level

[Query]
  run      Run a query

[Server]
  server   Work with a server

[commands]
  plugin   Manage plugins
```

Categories appear in the order of the modules. Those that only methods use come first.

## Argument types

An option can be a `String`, a number such as `Int` or `Double`, or a `Boolean` flag that is `true`
when present.

### Optional values

```scala
case class ServerApp(
  @option(prefix = "-c,--config", description = "Config file")
  config: Option[String] = None,
  @option(prefix = "-p,--port", description = "Port")
  port: Option[Int] = None
)
```

### Repeated options

```scala
case class TagApp(
  @option(prefix = "-f,--file", description = "Input files")
  files: Seq[String] = Seq.empty,
  @option(prefix = "-t,--tag", description = "Tags")
  tags: Seq[String] = Seq.empty
)
```
```bash
$ app -f a.txt -f b.txt -t foo -t bar
```

### Key-value options

```scala
case class PropsApp(
  @option(prefix = "-D", description = "System property")
  props: Seq[KeyValue] = Seq.empty
)
```
```bash
$ app -Dfoo=bar -Dbaz=qux
# props = Seq(KeyValue("foo", "bar"), KeyValue("baz", "qux"))
```

## Nested options

To group related options, put them in a nested case class:

```scala
case class GlobalOptions(
  @option(prefix = "-v,--verbose", description = "Verbose")
  verbose: Boolean = false,
  @option(prefix = "--config", description = "Config")
  config: Option[String] = None
)

case class DeployApp(
  global: GlobalOptions,
  @argument(name = "target", description = "Target")
  target: String = ""
)
```

```bash
$ app --verbose --config app.conf target.txt
```

## Option formats

The launcher accepts these forms:

```bash
$ app --count 100           # Long option with space
$ app --count=100           # Long option with equals
$ app -c 100                # Short option with space
$ app -c=100                # Short option with equals
```

## Help

The launcher generates the help text:

```scala
val launcher = Launcher.of[MyApp]
launcher.printHelp
```

A help flag applies to the command it follows. `app --help` prints the top-level help, and
`app compile --help` prints the options of the `compile` sub-command. `app` or a module without a
command also prints its help, unless `withShowHelpOnNoArgs(false)` is set.

With `withProgramName("app")`, the help and the error messages show the whole command, such as
`app server job list`.

To change the layout, extend `HelpPrinter` and pass it to `withHelpPrinter`. Override
`render(help: CommandHelp)` to get the categories. Do the same in a subclass of `DefaultHelpPrinter`:
its other `render` method isn't called for a command with categories.

## Mistyped commands and options

An unknown command throws `UnknownCommandException`. With a program name, its message suggests the
closest command:

```
Unknown command: app server job lst. Did you mean `app server job list`? `app server job --help` lists the commands
```

By default, options and arguments that a command doesn't take are ignored. To fail with
`UnknownArgumentException` before the command runs, turn on `withRejectUnknownArgs`:

```scala
try cli.withRejectUnknownArgs(true).execute(args)
catch
  case e: (UnknownCommandException | UnknownArgumentException) =>
    println(e.getMessage)
```

## Configuration

```scala
val configured = Launcher.of[MyApp]
  .withHelpPrefixes(Seq("-h", "--help", "-?"))
  .withShowHelpOnNoArgs(true)
  .withProgramName("myapp")
  .withRejectUnknownArgs(true)
```

## Run a command

`Launcher.execute[A](args)` returns the parsed instance. `Launcher.of[A].execute(args)` also tells
whether the help was shown and which command method ran:

```scala
val result = Launcher.of[MyApp].execute(args)

if result.showedHelp then
  System.exit(0)

// For commands with methods
val gitResult = Launcher.of[GitCommand].execute(Array("init", "myrepo"))
gitResult.executedMethod match
  case Some((method, returnValue)) =>
    println(s"Executed ${method.name}: ${returnValue}")
  case None =>
    println("No method executed")
```

## Example: a CLI with sub-commands

```scala
import wvlet.uni.cli.launcher.*
import wvlet.uni.cli.Tint

@command(description = "File management tool")
class FileTool(
  @option(prefix = "-v,--verbose", description = "Verbose output")
  verbose: Boolean = false
):
  @command(description = "Copy files")
  def copy(
    @argument(name = "source", description = "Source file")
    source: String,
    @argument(name = "dest", description = "Destination")
    dest: String
  ): Unit =
    if verbose then println(s"Copying ${source} to ${dest}")
    // Implementation...
    println(Tint.green("Done!"))

  @command(description = "Delete files")
  def delete(
    @argument(name = "path", description = "File path")
    path: String,
    @option(prefix = "-f,--force", description = "Force delete")
    force: Boolean = false
  ): Unit =
    if verbose then println(s"Deleting ${path}")
    // Implementation...
    println(Tint.green("Done!"))

object Main:
  def main(args: Array[String]): Unit =
    Launcher.of[FileTool].execute(args)
```

Usage:
```bash
$ filetool copy source.txt dest.txt --verbose
$ filetool delete temp.txt --force
$ filetool --help
$ filetool delete --help
```
