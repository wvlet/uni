# Emit equal values from throttleLast

`throttleLast` (and its alias `sample`) compared the latest value with the last emitted one to tell
whether a window had a new value. A new value equal to the last one was dropped, so a repeated event
such as a click carrying `()` was lost after the first.

Keep the waiting value in an `AtomicReference` and take it when emitting. An empty reference means
the window had no new value, so no comparison is needed. Taking it atomically also keeps the timer
and the end of the source from both emitting one value when they run on different threads.

Dropping equal consecutive values is a separate concern, for a later `distinctUntilChanged`.
