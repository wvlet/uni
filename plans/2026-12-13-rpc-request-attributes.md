# Let RPC methods read the identity that AuthFilter sets

## Goals

- An RPC method can take a `RequestAttributes` parameter and read `Auth.Identity`, the identity `AuthFilter` stored. Today `AuthFilter` can only gate an RPC service (401 before dispatch); the method itself can't tell who called it, so per-user permission checks are impossible.
- These server-provided parameters can never be set by a caller: not from the JSON body, not from MCP tool arguments, and not by a generated client.

## Background

- Router endpoints already bind `Request` and `RequestAttributes` parameters from the server-side request (`HttpRequestMapper.bindParameter`). RPC doesn't: `RPCDispatcher.handle` builds every argument from the `"request"` JSON object through `MethodCodec.decodeParams`.
- Today such parameters are decoded from caller JSON like any other: `"attrs": {}` decodes to `null` for `RequestAttributes`, and `Request` is a case class, so a caller can already build a `Request` with its own headers. This PR closes that hole too.
- `RequestAttributes` never travel on the wire, so the only spoofing risk is uni itself reading such a parameter from caller input.
- RPC parameters are derived in these places: weaver building in `RPCRouter` and `RPCClient.build`, decoding in `MethodCodec`, request encoding in `RPCClient` (positional), MCP tool validation (`MCPServer.validateRoute`) and input schemas (`JsonSchema.ofMethodArgs`), the codegen `ServiceScanner` (Java reflection, not Surface), and the access log (`RPCArgsLog`, which already skips both types). OpenAPI output covers Router endpoints only, not RPC.
- Transports that synthesize their own `Request` before dispatch: MCP (stdio and HTTP, and the in-browser `UiAgent`) and Electron IPC.
- MCP `tools/call` wraps tool arguments in a fresh internal `Request` and reuses `RPCDispatcher`, so the HTTP request's attributes are lost on the way in.

## Design

Lane: Standard — this changes a security boundary (who may set an argument the server trusts).

- **Server-provided parameter**: a parameter whose type is exactly `RequestAttributes`, the same rule the router uses. One shared predicate (with a Surface form and a Java `Class` form for the codegen) decides it everywhere.
- **`Request` parameters are refused** when an RPC router or client is built, with a message pointing to `RequestAttributes`. A raw `Request` means different things per transport (HTTP, MCP, Electron) and exposes the `Authorization` header; it can be added later when a use case needs it. Refusing also closes today's hole where a caller builds a `Request` from JSON.
- **Codec**: keeps the full argument list but builds no weaver for a server-provided slot and maps no body key to it, so a body key with the same name (any casing) is ignored like any unknown key.
- **Dispatcher**: fills server-provided slots from the incoming request's attributes.
- **Service code**: `def whoAmI(attrs: RequestAttributes): User = attrs.get(Auth.Identity)...`. A request without `AuthFilter` gets empty attributes, so the method decides what "no identity" means.
- **RPCClient**: `call`/`stream` (sync and async) take only the wire parameters, in declaration order, and refuse a wrong argument count instead of silently dropping or shifting values (today `zip` drops extras).
- **Generated clients**: the codegen leaves these parameters out of the generated method signatures, so a client can't even pass one.
- **MCP**: tool validation accepts them and input schemas leave them out. Over the HTTP transport, the tool-call request carries the HTTP request's attributes (through an internal `handleMessage` overload), so a tool behind `AuthFilter` sees the same identity. Over stdio and in the `UiAgent` there is no HTTP request, so the attributes are empty.
- **Electron IPC**: binds empty attributes; IPC authentication is out of scope.
- **Docs and rules**: add an "Identity in RPC methods" section to `docs/http/auth.md`, document server-provided parameters and how a client calls such a method in `docs/http/rpc.md`, and add a rule to `design/auth.md` that server-provided parameters are never read from caller input.
- Tests cover: binding on the dispatcher, spoof attempts through the JSON body (`"attrs": {}`, any casing), refusal of `Request` parameters, `RPCClient` argument encoding and the count check, the generated client signature, MCP schema and HTTP identity pass-through, and an `AuthFilter` + RPC end-to-end check in the fake-IdP suite (JVM and Node.js).

## Alternatives and Why Not?

- **A thread-local `RPCContext.current`** (Airframe's approach): breaks across `Rx` async boundaries and on Scala.js, and hides the dependency from the method signature.
- **Inject only the identity type, e.g. a `UserIdentity` parameter**: the identity type is application-defined, so the dispatcher can't tell it apart from a JSON-decoded case class; that would be exactly the spoofing hole this PR closes.
- **Bind `Request` too, as the router does**: its meaning differs per transport and it hands the raw `Authorization` header to service code; `RequestAttributes` is enough to read the identity.
- **Hide the parameters from MCP but skip the HTTP pass-through**: MCP tools on a hosted server behind `AuthFilter` would then see no identity, which is the case this goal needs.
