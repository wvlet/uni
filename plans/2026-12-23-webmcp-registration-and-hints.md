# WebMCP: wait for registration, and tool hints

## Goals

- Code that needs the page's WebMCP tools can wait until the browser has registered them.
- A browser agent knows that `act` has effects, and that the other tools return text the page or its users control.

## Background

- `installWebMcp()` returns before Chrome's `registerTool` promises settle, so `getTools()` in the same tick sees no tools.
- WebMCP tool annotations have `readOnlyHint`, `consequentialHint`, and `untrustedContentHint`. `UiAgent` set only the first.
- Uni's MCP server listed no annotations.

## Design

- Lane: Standard for the hints, since they change the tool surface. The user approved them on 2026-12-23 (Decision 3 of the goal). The rest is additive.
- `installWebMcp()` returns a `WebMcpRegistration`. It is still a `Cancelable`, so existing code compiles. Its `registered` emits the tool names once the browser has answered for all of them.
- A new `@toolHints` annotation sits next to `@description` on a service method. The MCP server and WebMCP both read it, so the two can't differ.
- Tools without `@toolHints` list no annotations, as before.

## Alternatives and Why Not?

- Return `Rx[Cancelable]`: callers would have nothing to cancel until it emits, and existing code would break.
- Set the hints by tool name in `installWebMcp`: the MCP server would need its own copy.
- Map `consequential` to MCP's `destructiveHint`: they mean different things, and `act` is not always destructive.
