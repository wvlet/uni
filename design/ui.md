# uni-ui

This page owns what of uni-ui is public API beyond its Scala signatures, and how its components combine Rx inputs. User-facing behavior is in [`docs/dom/`](../docs/dom/); browser-test traps are in [Testing](testing.md#browser-tests).

- uni-ui CSS class names, `--uni-*` tokens, and `data-state` and other `data-*` attribute values are public API: renaming one is a breaking change, and it goes in [`docs/guide/for-ai-agents.md`](../docs/guide/for-ai-agents.md) like any API change.
- App CSS outside a layer beats uni-ui's `@layer uni` rules; only `!important` inside the layer wins. Use it where an app's global rule (such as `scrollbar-width`) would break a component.
- A mixed `join` emission (one input updated, the other not yet) is painted in the same task, so it is a bug only when it has a lasting effect: cleared state, a rebuilt row, or lost focus. `DataTable` and `Tree` keep `rows` as the first join input and read the current sort or expansion with `.get` in the row function.
- In a `RuleTokenizer` rule, `^` matches at every position: rules match from the current position with anchoring bounds on the matcher region. A line-start construct (a Markdown heading, a YAML `---`) needs a state that only the first token of a line sees and that is cut at the line end; see [`LineScopedTokenizer`](../uni/src/main/scala/wvlet/uni/text/syntax/LineScopedTokenizer.scala). Rules can't use look-around either, since Scala Native's regex engine lacks it.
