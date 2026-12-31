# IO

The `IO` object has the file system operations and runs subprocesses.

```scala
import wvlet.uni.io.{IO, WriteMode}
```

## File system operations

`IO` has all file system operations of `FileSystem`:

```scala
// Read and write files. Paths can be plain strings
val content = IO.readString("file.txt")
IO.writeString("file.txt", "hello", WriteMode.Create)

// Directory operations
IO.list("some/dir")
IO.createDirectory("some/nested/dir")

// Use IO.path(...) to build an IOPath for composition or to inspect parts
val path = IO.path("some") / "nested" / "dir" / "file.txt"
println(path.fileName)   // "file.txt"
```

For the full file system API, see [FileSystem](filesystem.md).

## Subprocess execution

`IO` has three methods that run external commands:

| Method | Behavior |
|--------|----------|
| `IO.run` | Runs the command, captures its output, and returns a `CommandResult` |
| `IO.call` | Same as `run`, but throws when the exit code is not zero |
| `IO.spawn` | Starts the process without waiting, and returns a `Process` handle |

### IO.run

`IO.run` runs a command and captures its output. Pass one command line, which `run` splits into arguments, or pass the arguments separately:

```scala
import wvlet.uni.io.IO

// One command line, split into arguments
val result = IO.run("ls -la /tmp")

// Separate arguments
val listing = IO.run("ls", "-la", "/tmp")

println(result.exitCode)  // 0
println(result.stdout)    // file listing
println(result.stderr)    // empty
println(result.isSuccess) // true
```

A quoted argument stays one argument:

```scala
IO.run("sh -c 'echo hello world'")
IO.run("""grep -r "TODO" src/""")
```

A non-zero exit code doesn't throw:

```scala reset
val result = IO.run("sh -c 'exit 42'")
result.exitCode  // 42
result.isSuccess // false
```

### IO.call

`IO.call` is the same as `run`, but throws `NonZeroExitCodeException` when the exit code is not zero:

```scala reset
import wvlet.uni.io.{IO, NonZeroExitCodeException}

val result = IO.call("echo", "hello")
result.stdout.trim // "hello"

// Throws NonZeroExitCodeException
try
  IO.call("sh", "-c", "exit 1")
catch
  case e: NonZeroExitCodeException =>
    println(s"Exit code: ${e.exitCode}")
```

### IO.spawn

`IO.spawn` starts a process and returns at once. The returned `Process` gives access to the stdin, stdout, and stderr streams:

```scala
import wvlet.uni.io.IO

val proc = IO.spawn("cat")
proc.stdin.write("hello".getBytes("UTF-8"))
proc.stdin.close()

val output = String(proc.stdout.readAllBytes(), "UTF-8")
proc.waitFor() // 0
```

To stop waiting after a timeout, pass the time to `waitFor`:

```scala reset
import java.util.concurrent.TimeUnit

val proc = IO.spawn("long-running-command")
if proc.waitFor(5, TimeUnit.SECONDS) then
  println(s"Exited with: ${proc.exitValue()}")
else
  proc.destroyForcibly()
```

## ProcessConfig

All three methods accept a `ProcessConfig`:

```scala reset
import wvlet.uni.io.{IO, ProcessConfig}

val config = ProcessConfig.default
  .withWorkingDirectory(IO.path("/tmp"))
  .withEnv("MY_VAR", "value")
  .withRedirectErrorToOutput(true)

val result = IO.run(Seq("my-command", "--flag"), config)
```

| Option | Description |
|--------|-------------|
| `withWorkingDirectory(dir)` | Set the working directory |
| `withEnv(key, value)` | Add an environment variable |
| `withEnv(vars)` | Add multiple environment variables |
| `withInheritIO(true)` | Use the stdin, stdout, and stderr of the parent process |
| `withRedirectErrorToOutput(true)` | Merge stderr into stdout |

## Platform support

| Feature | JVM | Scala Native | Scala.js |
|---------|-----|--------------|----------|
| File operations | Supported | Supported | Node.js, and [in memory](./filesystem#cross-platform-support) on browser pages |
| Subprocess execution | Supported | Supported | `IO.run` and `IO.call` on Node.js. Not in browsers |

`IO.spawn` works on the JVM and Scala Native only. On Node.js, `withRedirectErrorToOutput(true)`
appends stderr after stdout. It doesn't interleave the two.
