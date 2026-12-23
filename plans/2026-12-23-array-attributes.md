# Report GenAI finish reasons as an array attribute

## Goals

- `gen_ai.response.finish_reasons` is an array of strings, as the GenAI conventions define it, so trace backends can match one reason.

## Background

- Attribute values were scalars only, so several reasons were joined with commas.

## Design

- Lane: Standard, pre-approved. It adds a case to a public type.
- `AttributeValue` also allows `Seq[String]`, and `Span.setAttribute` takes one. OTLP sends it as an `arrayValue`.
- UI event attributes share the type, so their sinks pass arrays on too. The UI telemetry relay still drops them, since it accepts only flat values from a browser.

## Alternatives and Why Not?

- Arrays of numbers and booleans: OpenTelemetry allows them, but no attribute here uses them.
