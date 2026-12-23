# Trace WebSocket upgrades

## Goals

- A server with a `TelemetryFilter` records a server span for each WebSocket upgrade, so refused and slow handshakes show up in traces.
- Which filters and authentication run on an upgrade stays the same.

## Background

- Server filters don't run on upgrades. A route has its own filter instead, usually for authentication. So `TelemetryFilter`, a server filter, never saw them.

## Design

- Lane: Standard, pre-approved.
- When the server's filters include a `TelemetryFilter`, every WebSocket route is served with its tracing around the route's own filter. All servers take their routes from one shared method, so they behave the same.
- The span is named after the route's path. It ends when the handshake is decided, with status 101 or the status of the rejection.
- The route's filter and the WebSocket handler can read the span from the request, as an HTTP handler can.
- Upgrades refused before the route's filter runs (host, origin, malformed) get no span. HTTP requests refused by the host check get none either.

## Alternatives and Why Not?

- Run all server filters on upgrades: it changes which requests authentication and other filters see.
- A span for the whole session: it could stay open for days, and exporters send a span only when it ends.
