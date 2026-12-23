# WeaverConfig for RPC, MCP, and request bodies

## Goals

- A service can choose its JSON format, such as the discriminator field of sealed traits, on every server path.
- Requests and responses of one service use the same format.

## Background

- `RouterHandler.withWeaverConfig` exists, but it covers only returned values. A request body with a custom discriminator is refused.
- RPC and MCP always use the default config. The MCP tool schema can already take a discriminator name, but nothing sets it.
- RPC over HTTP, Electron, and MCP share the codecs of `RPCRouter`.

## Design

- Lane: Standard, pre-approved. It adds public API; defaults and wire formats don't change.
- `RPCRouter.withWeaverConfig(config)` sets it for the service. Every transport and the MCP tool schemas follow, so they can't disagree.
- `RPCClient.withWeaverConfig(config)` is the client side. Both sides must use the same config.
- `RouterHandler.withWeaverConfig` also covers request bodies.
- `packBytesAsBinary` has no effect on RPC: JSON has no binary type, and streams already send bytes as binary.

## Alternatives and Why Not?

- Set it on `RPCHandler`, `RPCDispatcher`, and `MCPServer`: three places, and an MCP schema could name another field than the dispatcher reads.
- Set it on `Http.server`: the format belongs to a service, and a server can host several.
- Send the config to the client: it would change the wire format.
