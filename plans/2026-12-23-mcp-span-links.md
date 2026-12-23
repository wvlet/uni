# Link the HTTP server span from MCP server spans

## Goals

- From an MCP server span whose parent is the MCP client, a user can still reach the HTTP request that carried the message.

## Background

- The parent of the span comes from the caller's `params._meta`, as the MCP conventions ask. They also ask for a link to the span that was current, such as the one of the HTTP server. Uni had no span links.

## Design

- Lane: Standard, pre-approved. It adds a member to `Span` and `SpanData`.
- `Span.addLink(context)` records a link, and OTLP sends it in `links`.
- The MCP server adds one when `_meta` supplies the parent and another span is current. Otherwise the current span is the parent, as before.

## Alternatives and Why Not?

- Links with attributes: OpenTelemetry allows them, but nothing here needs them.
