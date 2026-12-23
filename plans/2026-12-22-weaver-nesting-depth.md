# Limit the nesting depth weavers read

## Goals

- `Weaver.unweave` on deeply nested, untrusted MessagePack fails with a `MessageException` that callers can catch, on every platform.

## Background

- 200,000 nested one-element arrays (200 KB) end `unweave` in a `StackOverflowError`, which `NonFatal` doesn't catch. Every recursive weaver has this problem: `Any`, `JSONValue`, recursive case classes, and weavers from a `Surface`. Recursive enums don't, because they read a `Value` first.
- `unpackValue`, the JSON writers, and `JSONScanner` already stop at 512 levels.

## Design

Lane: Standard, a security boundary; the user approved the fix on 2026-12-22.

- `WeaverContext` counts the arrays and maps around a value. Containers take the context of an element from `newChild`, which fails at 512 levels.
- `Option` and `Optional` add no level, because they add none in MessagePack. A recursive `Option` field can therefore use the whole limit.
- A context keeps its first error. The error at the limit leaves the input unread, so skipping the rest can raise a second one that would hide it.
- `newChild` is public, for custom weavers. Streaming RPC keeps its separate check, which also covers custom weavers that don't use it.

## Alternatives and Why Not?

- **Scan the bytes in `unweave` first.** Can't miss a weaver, but costs 10–78% of the decoding time on the JVM, and doesn't cover direct calls of `unpack`.
- **Catch the `StackOverflowError`.** Depends on how each platform handles a full stack, and the stack may overflow in the caller's code instead.
