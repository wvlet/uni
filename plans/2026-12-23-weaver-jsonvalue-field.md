# Decode JSONValue fields of derived Weavers

## Goals

- A `JSONValue` or `Option[JSONValue]` field of a case class that derives `Weaver` round-trips on the JVM, Scala.js, and Native.
- A field type that Uni can't encode no longer turns into null without an error.

## Background

- `JSONValueWeaver` exists, but neither derivation nor `Weaver.fromSurface` finds it. The field falls back to a weaver that writes `{}` and reads null.
- The fallback is deliberate (#511): a class with an abstract field must still compile and derive.
- With an `Option` field, the null becomes `None`, and a typed read-modify-write stores the loss.

## Design

Lane: Express. A bug fix with a clear diagnosis, pre-approved by the user.

- `JSONValue` becomes a built-in type of derivation and of `fromSurface`.
- `JSONObject` and `JSONArray` fields use plain JSON too. Their contents were lost before, so no working data changes format.
- `JSONString`, `JSONLong`, and the other scalar case classes keep their `{"v":...}` format, which already round-trips.
- JSON null in a `JSONValue` field reads as `JSONNull`; in an `Option[JSONValue]` field it reads as `None`.
- Other unsupported types still derive and still write `{}`. Reading a non-null value fails with an error that names the type.

## Alternatives and Why Not?

- **Fail at derivation.** Undoes #511: classes that only write, or that leave the field empty, would stop compiling.
- **Fail on write too.** Breaks callers that write such values for display, where `{}` is acceptable.
