# Loopback host literals for the Host allowlist

## Goals
- The loopback check (`isLoopbackAddress`, renamed `isLoopbackHost`) treats only loopback literals as loopback, never DNS names such as `127.evil.example`.
- One helper for loopback hosts, shared by the server's default `Host` allowlist and `AuthHttp.isSecure`.

## Background
- `defaultAllowedHosts(bindHost)` picks `LoopbackHosts` for a loopback bind host, otherwise `"*"`. It is the only caller of `isLoopbackAddress`.
- Today any host starting with `127.` counts, so a server bound to a DNS name like `127.evil.example` gets the loopback allowlist.
- `AuthHttp.isLoopbackLiteral` (Jwks.scala) already checks literals but only bracketed IPv6.

## Design
- Lane: Express — clear diagnosis, small fix; the direction was authorized in the launch prompt (security boundary, pre-approved).
- `HttpServerSecurity.isLoopbackHost` (package `wvlet.uni`-private): `localhost`, IPv4 `127.x.y.z`, IPv6 `::1` in any zero-compressed form, with or without brackets.
- `127.1` / `127.0.1` short forms: accepted. inet_aton and the JDK parse them as 127.0.0.1, an all-numeric name is never a DNS name, and rejecting them would widen the default allowlist to `"*"` for a loopback server. Each part must be 0-255.
- `AuthHttp.isSecure` calls the shared helper; its private copy goes away.
- Tests cover `127.evil.example`, `127.0.0.1.evil.example`, `127.1`, `127.256.0.1`, `localhost`, and IPv6 forms.

## Alternatives and Why Not?
- Resolve the name with `InetAddress`: blocks on DNS, and Scala.js has no resolver.
- Reject `127.1`: makes the server default to `"*"` for a loopback bind, the weaker setting.
