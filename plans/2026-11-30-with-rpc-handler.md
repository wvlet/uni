# withRPCHandler: a shortcut for serving an RPC router

## Goals

- Make the RPC quick start shorter: `.withRPCHandler(router)` instead of `.withRxHandler(RPCHandler(router))`, with one import fewer.

## Background

- Serving one RPC router is the common case, and every quick start repeats the wrapping.
- `Http.server` (every platform) and `Netty.server` (JVM only) are the current entry points. `NodeServer` and `NativeServer` are deprecated.

## Design

- Lane: Standard, because it adds public API. The user proposed the API by name, which confirms the direction. Merging still needs the user's approval (AGENTS.md).
- User flow: build a router, pass it to `withRPCHandler`, start the server. A server that outgrows it goes back to `withRxHandler`.
- Add it to `HttpServerConfig` and `NettyServerConfig`. It means exactly `withRxHandler(RPCHandler(router))`, so it replaces an earlier handler.
- Keep `RPCHandler` public, for `withDetailedErrors` and for combining handlers.
- Docs and the `uni` skill lead with the shortcut. Fix related text that still calls the handlers JVM-only. The introduction post's code is refreshed, as docs/AGENTS.md asks; its text stays as published.
- `examples/rpc-native` keeps its hand-built `RPCDispatcher`, which its benchmark measures.
- Tests: the configured handler serves a router's method (in process, shared tests), and hidden error messages on the Netty config.

## Alternatives and Why Not?

- Overload `withRxHandler(router)`: the name no longer says that RPC is served.
- `withRPC[Api](impl)`: shorter, but needs an inline method and hides the router.
- Add it to `HttpServerConfigBase`: the trait has no setters, and the deprecated entry points need nothing new.
