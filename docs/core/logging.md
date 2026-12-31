# Logging

`wvlet.uni.log` writes log messages with the source location of each call. It works on the JVM,
Scala.js, and Scala Native.

## LogSupport trait

To add logging to a class, extend `LogSupport`:

```scala
import wvlet.uni.log.LogSupport

class MyService extends LogSupport:
  def process(data: String): Unit =
    info(s"Processing: ${data}")
    debug("Detailed information")

    try
      riskyOperation()
    catch
      case e: Exception =>
        error("Operation failed", e)
```

## Log levels

The log levels, from the most severe:

| Level | Method | Use case |
|-------|--------|----------|
| ERROR | `error()` | Errors requiring attention |
| WARN | `warn()` | Potential issues |
| INFO | `info()` | General information |
| DEBUG | `debug()` | Debugging details |
| TRACE | `trace()` | Fine-grained tracing |

## Logger configuration

### Setting log levels

```scala
import wvlet.uni.log.{Logger, LogLevel}

// Set global default
Logger.setDefaultLogLevel(LogLevel.DEBUG)

// Set for one class. LogSupport names its logger after the full class name
Logger("com.example.MyService").setLogLevel(LogLevel.TRACE)
```

### Creating named loggers

```scala
val logger = Logger("MyApp")
logger.info("Application started")
logger.debug("Configuration loaded")
```

## Zero-overhead logging with Scala macros

The logging methods are `inline` macros. A message is evaluated only when its log level is enabled,
so you don't need to wrap expensive messages in level checks:

```scala
// expensiveComputation() is only called if DEBUG is enabled
debug(s"Result: ${expensiveComputation()}")
```

## Source location

By default, each log message ends with its source location:

```
2024-01-15 10:30:45.123+0900  info [MyService] Processing: data - (MyService.scala:14)
```

The macros record the `(file:line)` location at compile time.

## Writing logs to a file

`FileLogHandler` writes log records to a file and rotates the file. It works on the JVM,
Scala.js (Node.js), and Scala Native.

```scala
import wvlet.uni.log.{FileLogHandler, FileLogHandlerConfig, Logger}

val handler = FileLogHandler("app.log")
Logger.setDefaultHandler(handler)
```

By default, `FileLogHandler` rotates the file daily, at midnight UTC, and when it exceeds 100 MB. It keeps the
newest 100 rotated files and compresses each one with gzip. Rotated files are named
`{stem}-YYYY-MM-DD.{index}.log.gz`, in the folder of the active log.

### Tuning rotation

To change the rotation, pass a `FileLogHandlerConfig`:

```scala
import wvlet.uni.log.{FileLogHandler, FileLogHandlerConfig}

val config =
  FileLogHandlerConfig("app.log")
    .withMaxSizeInBytes(10 * 1024 * 1024) // 10 MB per file
    .withMaxNumberOfFiles(30)             // keep 30 rotated files
    .withCompressRotated(true)            // gzip rotated files

val rotatingHandler = FileLogHandler(config)
```

`FileLogHandlerConfig` has these options:

| Option | Effect |
|---------|--------|
| `withPath(p)` | Change the active log file path. |
| `withMaxSizeInBytes(n)` | Rotate once the active file exceeds `n` bytes. Default 100 MB. |
| `withMaxNumberOfFiles(n)` | Keep at most `n` rotated files. Rotation deletes the oldest. Default 100. |
| `withFormatter(f)` | Override the log formatter. Default `AppLogFormatter`. |
| `withLogFileExt(ext)` | Override the active-log extension (default `".log"`). |
| `withCompressRotated(b)` | Toggle gzip of rotated files. Default `true`. |
| `noCompression` | Disable gzip. Rotated files keep their configured extension (default `.log`). |
| `noRotation` | Disable rotation, and write a single file. |

### Writing without rotation

To write one file with no rotation, such as a debug log of a short-lived CLI, use `noRotation`:

```scala
val debugHandler = FileLogHandler(
  FileLogHandlerConfig("debug.log").noRotation
)
```

## Combining multiple handlers

A `Logger` can send log records to several handlers. Each handler has its own formatter and
level. For example, one logger can write colored output to the console and a rotated file.

```scala
import wvlet.uni.log.{
  ConsoleLogHandler, FileLogHandler, FileLogHandlerConfig,
  LogFormatter, LogLevel, Logger
}

val console = ConsoleLogHandler(LogFormatter.AppLogFormatter)
val file = FileLogHandler(
  FileLogHandlerConfig("app.log").withFormatter(LogFormatter.SourceCodeLogFormatter)
)

val root = Logger.rootLogger
root.clearHandlers
root.addHandler(console)
root.addHandler(file)
```

`addHandler` accepts any `java.util.logging.Handler`, such as `BufferedLogHandler` for tests,
`NullHandler`, or your own handler.

### Different formats per sink

Each handler has its own `LogFormatter`. Uni has these formatters:

| Formatter | Output | Use |
|-----------|-------|-------------|
| `AppLogFormatter` | Color, timestamp, level, logger | Command-line tools. The default of `FileLogHandler`. |
| `SourceCodeLogFormatter` | Adds the `(file:line)` source location | The default console output on the JVM and Scala Native. |
| `IntelliJLogFormatter` | Renders source as an IntelliJ-clickable link | Local dev runs inside IntelliJ. |
| `PlainSourceCodeLogFormatter` | `SourceCodeLogFormatter` without ANSI color | Files and CI logs that don't show ANSI color. |
| `SimpleLogFormatter` | Level and message | Smoke tests and prototypes. |
| `BareFormatter` | Message only | When the surrounding tool already adds context. |
| `TSVLogFormatter` | Tab-separated fields | Analysis with `cut` or `awk`. |
| `ThreadLogFormatter` | Adds the thread name | Debugging concurrency. |

### Different levels per sink

Set a low level on the logger, and let each handler filter with
`java.util.logging.Handler#setLevel`. `LogLevel.jlLevel` returns the `java.util.logging` level:

```scala
root.setLogLevel(LogLevel.DEBUG)   // permissive at the source

console.setLevel(LogLevel.INFO.jlLevel)   // console stays quiet
file.setLevel(LogLevel.DEBUG.jlLevel)     // file captures everything
```
