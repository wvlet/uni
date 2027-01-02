# Launcher: nested command groups, full command names in help, and categories

## Goals

- A CLI such as `wvlet server job list` needs only uni's launcher, with no layer of its own for groups, help, or errors.
- Programs written for uni 2027.1.0 compile without changes. Output changes only where a section below says so.

## Background

- `Launcher.addModule` makes groups one level deep. Help names only the last group, so it prints `usage: job ...`, and it lists all commands in one flat section.
- `app -l debug` without a command prints nothing. A mistyped option such as `--dry-rn` is ignored, and the command runs without it.
- wvlet adds these itself ([wvlet#4746](https://github.com/wvlet/wvlet/pull/4746)). It implements `HelpPrinter` with a lambda, and it reads the command name from the message `Unknown command: <name>`. Both must keep working until wvlet removes its layer.

## Design

Lane: Standard, since it adds public API and changes help output.

What the author of a CLI writes:

```scala
class App:
  @command(description = "Run a query", category = "Query")
  def run(...)

val job    = CommandLauncher.of[JobCommand]("job", "List, show, and cancel jobs")
val server = CommandLauncher.of[ServerCommand]("server", "Work with a server").addModules(Seq(job))

Launcher
  .of[App]
  .withProgramName("wvlet")
  .addModules("Project", Seq(model, flow))
  .addModules("Server", Seq(server))
```

What its user sees:

```
$ wvlet
usage: wvlet [options] <command>

[options]
  -h, --help   Display this help message

[Query]
  run          Run a query

[Project]
  model        Propose shared models
  flow         Run flows

[Server]
  server       Work with a server

$ wvlet server job lst
Unknown command: wvlet server job lst. Did you mean `wvlet server job list`? `wvlet server job --help` lists the commands
```

- **Groups:** a group is a `CommandLauncher` value that can hold other groups, to any depth. CLIs can share one, as wvlet's JVM and npm CLIs do. `addModule` stays.
- **Program name:** with `withProgramName`, help and errors show the whole command. Without it, help shows the path from the first group (`server job list`), and the top level still says `command`.
- **Categories:** a category is the title above a set of commands in help. The user never types it.
  - It comes from adding modules: `addModules("Server", Seq(server))` lists `server` under `[Server]`. The same call on a group gives categories to its subcommands.
  - Categories appear in the order in which their modules were added, so no separate setting lists or orders them.
  - Commands that are methods, such as `run`, belong to no module, so they name theirs: `@command(category = "Query")`. They join the modules of the same category. Categories that only methods use come first.
  - Commands without a category come last, under `[commands]`. Without any categories, the output is the same as today.
- **Help without a command:** `app -l debug` prints the same help as `app -h`. `withShowHelpOnNoArgs(false)` still turns this off. This changes existing programs: a class with command methods that also handles a flag alone, such as `app --version`, now prints help too, unless it exits by itself as wvlet does.
- **Unknown command:** the error names the closest command, or the same name in another group (`wvlet token` suggests `wvlet server token`). Without a program name, the message is the same as today.
- **Unknown option or extra argument:** `withRejectUnknownArgs(true)` makes it an error with the closest option, before the command runs. The message never includes the option's value, which may be a secret.
- **Errors** are subclasses of `IllegalArgumentException` that carry the command path, so a CLI can turn them into its own errors.
- **`HelpPrinter`:** existing printers keep working and get the full command name. A new method that they can override also gets the categories.

Not included: a clearer error for a value of the wrong type (`--limit ten`), which wvlet also checks itself. Removing wvlet's layer waits for a uni release.

## Alternatives and Why Not?

- **Varargs, `addModules("Project", model, flow)`.** The launcher already takes a `Seq` elsewhere (`withHelpPrefixes`), and shared groups are a `Seq` too.
- **Call it `name` or `subCommandName`.** A command already has a name, the word that the user types (`run`, `server`), and `addModule(name, description)` uses it for that.
- **A separate list, `withCategories("Query", "Project", ...)`.** It repeats what adding the modules already says, and the two can disagree.
- **Reject unknown options by default.** Safer for new CLIs, but command lines that work today would fail after an upgrade. It can become the default later.
- **Nest with a function, `addModule[Server](...)(_.addModule[Job](...))`.** It reads well for one tree, but a group can't be shared between two CLIs.
- **Add a categories parameter to `HelpPrinter.render`.** Every existing printer would stop compiling.
