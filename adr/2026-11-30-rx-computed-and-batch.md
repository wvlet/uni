# Glitch-free derived state: `Rx.computed` and `Rx.batch`

Design note: `plans/2026-11-30-rx-computed-and-batch.md`.

## Context

`RxVar` delivers a write at once, depth first, and operators are cold. `a.join(a.map(f))` therefore emits a mix of old and new values, related writes reach the UI one by one, and a `map` runs once per subscriber.

## Decision

- **State is separate from streams.** `RxState` has a current value: `RxVar`, `RxOptionVar`, and `RxComputed`. Operators keep their semantics.
- **Inputs are explicit.** Reading unlisted state or writing state inside the function throws `RxStateException` to the caller of `get` or to the writer, after the other subscribers were served. Errors are collected per thread during a delivery and thrown once, by the outermost write, batch, or subscription, so no subscriber or end is skipped. Misuse doesn't become an `OnError`, which a DOM section would only log, except when an operator's own function (`map`) calls `get`: operators turn any exception of their function into one.
- **A cell's identity is the version.** Each write stores a new cell, and a computed is current while its inputs still have the cells it was computed from. A counter could repeat when two threads write at once. A global epoch limits the check to once per node and write.
- **Subscribers register on the root variables.** A computed has no subscription to its inputs, so there is no activation, reference count, or dispose. The roots are fixed when it is created.
- **One delivery order.** A batch, and an unbatched write that reaches a subscribed computed, call the subscribers of all affected state in the order they subscribed. Each receives the current value if it differs from what it last received. Other unbatched writes are delivered as before.
- **No computed lock.** A result is stored only if its inputs didn't change meanwhile. A delivery counter per subscriber keeps its calls from overlapping: a thread that finds one running leaves the newest value to it. A variable's own subscribers are still called under its lock, one variable at a time (changed 2026-12-01, see below).
- **No rollback** in `batch`, and a body that returns an `Rx` or `Future` doesn't compile (`RxBatchBody`).
- A subscriber completes when all roots completed while it was subscribed, as with `join`, since an `RxVar` doesn't replay its end.

## Alternatives

- Automatic dependency tracking: dependencies vary with the branch taken, and a read in a later callback is silently untracked.
- A glitch-free `join`: it also combines event streams, where every emission counts.
- Edges between computed values with reference counts: subscribing and writing take locks in opposite orders.
- A queue for all `RxVar` writes: changes when `:=` takes effect everywhere.

## Consequences

- A variable with a subscribed computed delivers current values, so a re-entrant write no longer ends with an older value for its own subscribers.
- `forceUpdate` re-runs a computed, but an equal result isn't emitted. State mutated in place needs `map`.
- The order rule needs sources that subscribe to all inputs before they emit. `merge` doesn't.
- Consistency covers writes on one thread. With several writers, the last value is right.
- Code that mirrors a variable by subscribing, such as `GatedVar.follow`, catches up when the batch ends.

## Update (2026-12-01): `Rx.batch` removed before its first release

- `batch` drew its boundary around code, as an `async` block does. In Rx the boundary is a value: one emission, such as an object or the tuple of `join` and `zip`. State that must change together is one variable holding a case class, and `computed` derives from it.
- An asynchronous Rx run inside a batch compiled but wasn't batched. `RxBatchBody` saw only the body's result type, so it missed that, and rejected harmless results such as a new `RxVar`.
- Removing it also removed deferred writes and ends. The delivery order stays for a write that reaches a subscribed computed. The batch bullets above no longer apply.
- An operator that delivers each event in a batch (`rx.batched`) was considered. It has the same boundary problem at the next asynchronous step.
- Separate variables notify one at a time, such as two-way bindings. A computed over them emits the intermediate state, which is real, never a stale mix.
- `join` of two values mapped from one variable still emits mixed pairs. Use `computed`, or build the pair in one `map`.

## Update (2026-12-01): only inputs advance the epoch

- Every `RxVar` write incremented the global epoch, so threads that write unrelated variables contended: 8 threads took 164 ns per write on the JVM, against 7 ns before `computed`, and 243 ns against 24 ns on Scala Native. Now a variable advances it only once a computed derives from it: 16 and 54 ns. Writes to such inputs still contend.
- The mark is set when the computed is created, before it reads its inputs. A writer stores its cell before checking the mark, so either the epoch advances or the computed reads the new cell.
- Skipping the thread-local misuse check while no computed runs saves 2-3 ns per read, but needs a shared counter of running computeds, which made contended writes to inputs 1.5x (JVM) to 1.7x (Native) slower. The check stays.

## Update (2026-12-01): subscribers of a variable are called outside its lock

Design note: `plans/2026-12-01-rxvar-notify-outside-lock.md`.

- `RxVar` and `FutureVar` called their own subscribers under their monitors, so two threads whose subscribers subscribed to, wrote, stopped, or cancelled each other's variable deadlocked: all 32 combinations tested. Now the lock guards state only, and it isn't the variable's own monitor, which subclasses lock.
- The first thread to deliver owns the variable's deliveries. Another thread's delivery waits in a queue for the owner, and its call returns. Deliveries of one variable still don't overlap, as `v.join(v.map(f))` needs. Ownership per subscriber would lose that.
- Waiting writes are merged, as an `RxVar` need not propagate every change. Each cell carries its write number and that of the last forced write, so a merged forced write is still sent.
- A subscription sends the current state on its own thread before it returns. What arrives meanwhile is sent afterwards, a missed value before an end.
- The order within one thread is unchanged: nested deliveries run at once.
- Costs: `cancel` no longer waits for a delivery in flight, an owner's call returns only once nothing waits, and downstream code and misuse errors of another thread's write may run on the owner's thread. A subscription may overlap a delivery to the variable's other subscribers, so a `join` of one variable subscribed during a write races, as a `join` of two variables already did. `SettingStore` still writes under its own monitor.

## Update (2026-12-01): DataTable and Tree read the current state in their row functions

- `DataTable` joins `rows` with its sort, and `Tree` joins `roots` with its open rows. When the app derives `rows` from the sort, the mixed emission cleared the active cell, rebuilt its row, and dropped the focus. Both now take the joined value only as a trigger and read `sort.get` or `expanded.get`. `computed` doesn't apply, as `rows` and `roots` may be any `Rx`.
- This relies on `rows` being joined first: it is delivered before the sort's own emission, when the variable already holds the new value.
- Rows that subscribe to the sort after the table does can still be ordered by the new sort first. If an earlier subscriber rewrites the sort during its delivery, mapped rows end stale, as before.
- The other `join`s in `wvlet.uni.ui` stay: no mixed pair with a lasting effect was found.
