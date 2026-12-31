# Progress indicators

`ProgressBar` and `Spinner` show the progress of long-running work in a terminal. Use a progress
bar when you know the total amount of work, and a spinner when you don't.

## Progress bar

### Show a progress bar

```scala
import wvlet.uni.cli.ProgressBar

val bar = ProgressBar(total = 100).start()

for i <- 1 to 100 do
  Thread.sleep(50)
  bar.increment()

bar.finish()
```

### Style the bar

```scala reset
import wvlet.uni.cli.{ProgressBar, Tint}

val bar = ProgressBar(total = 1000)
  .withWidth(30)                    // Bar width
  .withPrefix("Downloading: ")      // Text before bar
  .withSuffix(" files")             // Text after bar
  .withShowPercent(true)            // Show percentage
  .withShowCount(true)              // Show count (e.g., 50/100)
  .withColor(Tint.cyan)            // Bar color
  .start()
```

### Update progress

```scala reset
val bar = ProgressBar(total = 100).start()

// Set to specific value
bar.update(50)

// Increment by 1
bar.increment()

// Increment by specific amount
bar.increment(10)

// Check if complete
if bar.isComplete then
  bar.finish()
```

### Finish or fail

```scala reset
val bar = ProgressBar(total = 100).start()

try
  for i <- 1 to 100 do
    bar.increment()
    riskyOperation(i)
  bar.finish()  // Success
catch
  case e: Exception =>
    bar.fail()  // Failure
    throw e
```

## Progress bar options

| Option | Description | Default |
|--------|-------------|---------|
| `total` | Total items to process | Required |
| `width` | Width of the bar in characters | 40 |
| `complete` | Character for completed portion | █ |
| `incomplete` | Character for incomplete portion | ░ |
| `prefix` | Text before the bar | "" |
| `suffix` | Text after the bar | "" |
| `showPercent` | Show percentage | true |
| `showCount` | Show item count | false |
| `color` | Bar color | Tint.green |
| `hideCursor` | Hide cursor during progress | true |

## Spinner

A spinner shows that work is running when you don't know how long it takes:

```scala
import wvlet.uni.cli.Spinner

val spinner = Spinner()
  .withText("Loading...")
  .start()

// Do work...
Thread.sleep(3000)

spinner.stop()
```

### Spinner options

```scala reset
import wvlet.uni.cli.{Spinner, SpinnerStyle, Tint}

val spinner = Spinner()
  .withText("Loading...")
  .withSpinner(SpinnerStyle.Line)
  .withColor(Tint.magenta)
  .withEnabled(true)
  .withHideCursor(true)
```

### Spinner styles

```scala
import wvlet.uni.cli.{Spinner, SpinnerStyle}

// Different animation styles
Spinner().withSpinner(SpinnerStyle.Default)
Spinner().withSpinner(SpinnerStyle.Line)
```

`spinner.start("Processing...")` replaces the text when the spinner starts.

### Succeed or fail

```scala reset
val spinner = Spinner().withText("Processing...").start()

// Mark as successful with message
spinner.succeed("Done!")

// Or mark as failed with message
spinner.fail("Error occurred")
```

### Turn off the spinner or its color

```scala reset
// Disable the animation: only the text and the result are printed, as plain lines
val spinner = Spinner().noSpinner.start("Test")
spinner.stop()

// Disable color output
val plain = Spinner().noColor
```

## Turn off progress output

To turn off a progress bar, pass `withEnabled(false)`. The calls stay the same but print nothing. A
spinner still prints its text and result as plain lines:

```scala reset
val isInteractive = System.console() != null

val bar = ProgressBar(total = 100)
  .withEnabled(isInteractive)
  .start()

// Works the same, but no output if disabled
bar.increment()
bar.finish()
```
