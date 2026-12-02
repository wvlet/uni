# Rx

This page owns the shape of Rx's public API. User-facing behavior is in [`docs/rx/`](../docs/rx/), and the event rules are checked by the Lean models in [`spec/lean/`](../spec/lean/README.md).

- An Rx update is one value. State that changes together is one `RxVar` of a case class, never a block-shaped API like the removed `Rx.batch`.
- `Rx.computed` lists its inputs: automatic dependency tracking would miss reads made in later callbacks.
