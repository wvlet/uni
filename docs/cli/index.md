# CLI utilities

`wvlet.uni.cli` builds command-line applications. It styles terminal output, shows progress, edits
input lines, and parses arguments. It runs on the JVM, Scala.js, and Scala Native. On Scala.js,
colors and progress output render in Node.js and are turned off in a browser.

## Overview

| Component | Description |
|-----------|-------------|
| [Terminal styling](./tint) | Colored terminal output with `Tint` |
| [Progress indicators](./progress) | Progress bars and spinners |
| [Line editing](./line-reader) | Line editing, history, and completion for REPLs |
| [Command launcher](./launcher) | Typed command-line argument parsing |

## Examples

### Colored output

```scala
import wvlet.uni.cli.Tint

println(Tint.green("Success!"))
println(Tint.red.bold("Error!"))
println(Tint.yellow.bgBlue("Warning"))
```

### Progress bar

```scala
import wvlet.uni.cli.ProgressBar

val bar = ProgressBar(total = 100).start()
for i <- 1 to 100 do
  Thread.sleep(50)
  bar.increment()
bar.finish()
```

### Command launcher

```scala
import wvlet.uni.cli.launcher.*

case class MyApp(
  @option(prefix = "-n,--name", description = "User name")
  name: String = "world",
  @option(prefix = "-v,--verbose", description = "Enable verbose output")
  verbose: Boolean = false
)

// Parse command-line arguments. The result is null when --help showed the help
val app = Launcher.execute[MyApp](args)
if app != null then
  if app.verbose then println(s"Running with name: ${app.name}")
  println(s"Hello, ${app.name}!")
```

## Package

```scala
import wvlet.uni.cli.*
import wvlet.uni.cli.launcher.*
```
