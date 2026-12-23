# Record the time to the first chunk of streamed GenAI calls

## Goals

- A user can see how long a streamed LLM call takes until its first output, as a metric and on the span.

## Background

- The GenAI conventions define `gen_ai.client.inference.time_to_first_chunk` and the span attribute `gen_ai.response.time_to_first_chunk`.
- They count only events with new output as chunks: text, refusals, reasoning, media, and tool-call names or arguments. Vendors send several events before the first one.

## Design

- Lane: Standard, pre-approved. It adds telemetry only.
- Each vendor client reports whether a stream event has output. The first such event sets the attribute and records the metric, at once rather than at the end of the stream.
- A stream without output, or a call that isn't streamed, records neither.
- The time starts with the span, before the request is built and signed.

## Alternatives and Why Not?

- Time the first event of any kind: vendors send a start event right away, so it would measure the connection and not the model.
