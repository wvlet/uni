# Rx.debounce

## Goals

- Run work once a burst of values ends, such as a search or a cell run after typing stops.

## Background

- `throttleLast` ticks during a burst, so it can't tell that typing stopped.
- Wvlet's playground writes this by hand with `setTimeout`, `clearTimeout`, and an unmount cleanup.
- `flatMap` already switches to the newest value, so `debounce` completes search-as-you-type.

## Design

- Lane: Standard (new public API, and a lane in the UI gallery). The direction was agreed in the R3
  operator review.
- `rx.debounce(time)` reads a `given RxTimeProvider`, as the other time operators do.
- The end of the source flushes the waiting value, as `sampleFrame` does. Cancelling drops it.
- An `OnError` passes at once and leaves the waiting value, since it doesn't end the stream.
- A value set while the timer fires starts a new wait. A generation number keeps a replaced timer
  that was already running from emitting it early.
- The gallery's throttle story gets a `debounce` lane.

## Alternatives and Why Not?

- A leading-edge option: `throttleFirst` covers it.
- R3's selector for a per-value quiet time: no use found.
- Dropping the waiting value at the end: the last edit would be lost.
