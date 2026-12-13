# Line editing

`LineReader` reads user input with line editing for REPLs and interactive command-line programs. The
same code runs on the JVM, as a Scala Native binary, and on Node.js.

It has these features:

- Emacs-style editing (Ctrl-A/E, Ctrl-K/U/W/Y, Alt-B/F, arrows, Home/End)
- History with Up/Down, Ctrl-P/N, and reverse search (Ctrl-R), saved to a file
- Tab completion
- Syntax highlighting with [Tint](./tint)
- Multi-line input, for example until a statement ends with `;`
- Custom key bindings, including chords such as Ctrl-J Ctrl-R
- Bracketed paste, so pasted multi-line text stays in one input
- Wide characters (CJK, emoji) and long lines that wrap

## Read lines

```scala
import wvlet.uni.cli.*

val reader = LineReader(
  LineReaderConfig()
    .withHistoryFile(".my_history")
    .withCompleter(Completer.words(Seq("select", "from", "where")))
    .withHighlighter(_.replace("select", Tint.cyan("select")))
    .withInputComplete(_.trim.endsWith(";"))
    .withContinuationPrompt("  | ")
)

// The same loop on every platform
def loop(reader: LineReader): Rx[Unit] = reader
  .readLine("> ")
  .flatMap {
    case LineResult.Line("exit") | LineResult.EndOfInput =>
      Rx.single(())
    case LineResult.Line(text) =>
      println(s"input: ${text}")
      loop(reader)
    case LineResult.Interrupted(_) =>
      loop(reader)
  }

loop(reader).run()
```

`readLine` returns an `Rx[LineResult]` that completes when the user presses Enter (`Line`), Ctrl-C
(`Interrupted`), or Ctrl-D on an empty line (`EndOfInput`). Chain reads with `flatMap` to keep one
code path for the JVM, Scala Native, and Node.js, where nothing can block. Code that never runs on
Scala.js can also block with `reader.readLine("> ").await`.

`LineReader` uses `TerminalIO.default`, the terminal of the platform it runs on.

## Wiring with Design

Pass the terminal to `LineReader` through [Design](../core/design) to swap it in tests. The
application binds `TerminalIO.default`, and a test overrides it with `TerminalIO.inMemory`, which
replays keystrokes and records the output:

```scala
import wvlet.uni.design.Design

class Repl(reader: LineReader):
  def run(): Rx[Unit] = loop(reader)

val design = Design
  .newDesign
  .bindInstance[LineReaderConfig](LineReaderConfig().withHistoryFile(".my_history"))
  .bindInstance[TerminalIO](TerminalIO.default)
  .bindProvider { (config: LineReaderConfig, io: TerminalIO) =>
    LineReader(config, io)
  }

// Application
design.build[Repl](_.run().run())

// Test: type "hello", then "exit"
val io = TerminalIO.inMemory(Seq("hello\r".getBytes, "exit\r".getBytes))
(design + Design.newDesign.bindInstance[TerminalIO](io))
  .run[Repl, Rx[Unit]](_.run())
```

The test runs the same way on the JVM, Scala Native, and Scala.js.

## Completion

A `Completer` returns the candidates that replace part of the input before the cursor.
`Completer.word` completes the word before the cursor. A single candidate is inserted with a
trailing space. For several candidates, the editor inserts their common prefix and lists them above
the prompt.

```scala
val files = Completer.word(delimiters = "'\"") { prefix =>
  listFiles(prefix).map { f =>
    // Keep typing into directories: no trailing space
    Candidate(f.path, complete = !f.isDirectory)
  }
}
```

## Key bindings

`KeyMap.emacs` is the default. Bind a key sequence, written in `^X` notation, to a built-in
`LineAction` or to custom code with `LineAction.Custom`. The custom code receives the
`LineEditor`, which can read and change the input, print above it, or accept it.

```scala
val runStatement = LineAction.Custom(
  "run-statement",
  editor =>
    editor.moveCursor(editor.buffer.length)
    editor.insert(";")
    editor.accept()
)

val config = LineReaderConfig()
  .withKeyMap(KeyMap.emacs.unbind("^J")) // Ctrl-J accepts by default; free it for chords
  .bind("^J^R", runStatement)
```

While the keys typed so far start a longer binding, the editor waits for the next key.

## Print while reading

`reader.printAbove(message)` prints a message above the prompt and draws the input again below it.
Use it to print from a background task. To stop a running task on Ctrl-C without exiting, register a
handler on the terminal:

```scala
val cancel = reader.terminal.onInterrupt(() => task.cancel())
try task.await
finally cancel.cancel
```

## Terminal access

`LineReader` reads from a `TerminalIO`. For key-driven UIs, use `TerminalIO` directly. It has
`enterRawMode()`, `exitRawMode()`, `readInput`, `size`, `write`, and `onInterrupt`. `KeyDecoder`
turns input bytes into `Key` events.

| Platform | Raw mode and window size |
|----------|--------------------------|
| JVM | libc `termios` through the Foreign Function & Memory API. Needs Java 22 or later |
| Scala Native | libc `termios` through a small C shim bundled with Uni |
| Scala.js | Node.js `process.stdin.setRawMode`. Not available in browsers |

In some cases, `LineReader` reads input line by line without editing and draws nothing:

- stdin or stdout isn't a terminal, such as a pipe, a file, or CI.
- The program runs on Windows.
- The JVM is older than 22.

On Java 22 and later, run the JVM with `--enable-native-access=ALL-UNNAMED` to turn off the warning
the JVM prints on the first native call.

To test code built on `LineReader` without a terminal, use `TerminalIO.inMemory(...)`. It replays
input and records output. See [Wiring with Design](#wiring-with-design).

## Example

[`examples/repl`](https://github.com/wvlet/uni/tree/main/examples/repl) is a small SQL-like REPL
with completion, highlighting, multi-line statements, and chord bindings.
