# Background task

`BackgroundTask[A, P]` runs a unit of work on a background worker. Another thread can cancel the
work and read its progress. The body is a plain block of code with no effect type, so it fits
long-running, blocking work such as a database query, a file scan, or a REPL evaluation.

- `A` is the result type that the body returns.
- `P` is the progress type that the body reports.

```scala
import wvlet.uni.control.BackgroundTask

val task = BackgroundTask.start[Int, Int] { ctx =>
  var sum = 0
  for i <- 1 to 100 do
    ctx.checkCancelled()        // abort cooperatively if cancelled
    sum += i
    ctx.reportProgress(i)       // publish progress (0–100)
  sum
}

val result = task.await()       // Result[Int] — blocks until done
println(result.getOrElse(0))    // 5050
```

## Start a task

`BackgroundTask.start` takes a body `TaskContext[P] => A` and returns a handle at once:

```scala
def start[A, P](body: TaskContext[P] => A): BackgroundTask[A, P]
```

On the JVM and Scala Native, the body runs on a daemon thread, so the caller can poll, cancel, and
wait at the same time. Scala.js has no threads, so the body runs during `start` and has finished
when `start` returns. See [Platform behavior](#platform-behavior).

## The task context

The body receives a `TaskContext[P]`:

| Method | Purpose |
|--------|---------|
| `isCancelled: Boolean` | `true` after a call to `cancel()`. Poll it in loops |
| `checkCancelled(): Unit` | Throws `TaskCancelledException` if the task is cancelled |
| `reportProgress(p: P): Unit` | Publishes the latest progress to the caller |
| `onCancel(hook: () => Unit): Unit` | Registers a hook that interrupts a blocking call in progress |

`cancel()` only sets a flag. The body stops when it checks `isCancelled` or calls
`checkCancelled()`, typically once per loop iteration.

A call blocked in native or FFI code can't check a flag. For such a call, register an `onCancel`
hook. The hook runs on the thread that calls `cancel()`:

```scala
val task = BackgroundTask.start[QueryResult, Unit] { ctx =>
  val handle = nativeQuery.start()
  ctx.onCancel(() => nativeQuery.interrupt(handle))  // e.g. duckdb_interrupt
  nativeQuery.awaitResult(handle)
}
```

## The task handle

| Method | Blocks | Returns |
|--------|--------|---------|
| `progress: Option[P]` | No | The latest reported progress, or `None` |
| `progressStream: Rx[P]` | No | A stream of progress that completes when the task ends |
| `poll: Option[Result[A]]` | No | `None` while the task runs, `Some(result)` after it ends |
| `await(): Result[A]` | Yes | The final result |
| `cancel(): Unit` | No | Sets the cancel flag and runs the `onCancel` hooks |
| `isCancelled: Boolean` | No | Whether `cancel()` was called |
| `isDone: Boolean` | No | Whether the task has ended |

### Results

`await()` and `poll` return a [`Result[A]`](../core/result), either `Success(value)` or
`Failure(error)`. `await()` returns a failure of the body as a `Failure` and doesn't throw it:

```scala
import wvlet.uni.util.Result

task.await() match
  case Result.Success(value) => println(s"Done: ${value}")
  case Result.Failure(e)     => println(s"Failed: ${e.getMessage}")
```

A cancelled task whose body calls `checkCancelled()` ends with `Failure(TaskCancelledException)`.

### Read progress

To draw a progress bar from another thread, read the `progress` snapshot:

```scala
while !task.isDone do
  task.progress.foreach(p => render(p))
  Thread.sleep(100)
```

To receive each update, subscribe to `progressStream`. The stream completes when the task ends:

```scala
task.progressStream.subscribe { p =>
  println(s"progress: ${p}")
}
```

The stream holds only the latest value, so an unread `progressStream` doesn't collect updates.

## Cancellation

```scala
val task = BackgroundTask.start[Unit, Int] { ctx =>
  while !ctx.isCancelled do
    doOneStep()
}

// later, from another thread:
task.cancel()
task.await()   // returns once the body observes the flag and exits
```

A call to `cancel()` after the task has ended does nothing, and it runs no `onCancel` hook.

## Platform behavior

| Platform | Worker | Concurrency |
|----------|--------|-------------|
| JVM | Daemon thread | Poll, cancel, and `await` from another thread |
| Scala Native | Daemon thread | Same as the JVM |
| Scala.js | Runs during `start` | None. The body ends before `start` returns |

The API is the same on Scala.js, but the body runs during `start`:

- The task has ended when `start` returns, so `cancel()` has no effect.
- A `progressStream` subscriber sees only the last reported value. Read the `progress` snapshot
  instead.

To run plain blocking code concurrently and wait for the results, see [Fiber](./fiber).
