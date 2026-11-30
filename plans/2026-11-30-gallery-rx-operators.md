# Gallery examples for changes, debounce search, and sampleFrame

## Goals

- A reader sees what `changes`, `debounce` + `flatMap`, and `sampleFrame` do, next to the docs that describe them.

## Background

- The 15 Rx stories cover `debounce` only beside the throttles, and have no `changes` or `sampleFrame`.
- The time axis shows 10 seconds, so a marble per frame would overlap. A frame example needs bursts, not a drag.

## Design

Lane: Standard — new user-facing examples, not approved yet. The prototype card decides, as the request asks.

- User flow: open a Rx page in the gallery, or an embed in the docs, press or type as its hint says, and compare lanes.
- `rx-values/changes`: two buttons change the name or the visits of one state. `state.map(_._1)` repeats the
  name on each count; `.changes` emits it only when it differs.
- `rx-async/debounce`: search-as-you-type. Lanes show the query, the searches actually sent, and the results. Clearing
  the field cancels the running search.
- `rx-time/frame`: three updates at once. `sampleFrame` emits the last within a frame, `throttleLast` on its tick.
- The docs embed each one in its operator's section, at a height that fits its Preview and Code tabs in Chromium.

## Alternatives and Why Not?

- A lane in the existing throttle story for `sampleFrame`: single clicks are slower than a frame, so it would look
  like the source.
- Replacing `rx-async/switch` with the debounced search: `flatMap` cancelling on its own is worth its own example.
