# Encode java.time.Duration on every platform

## Goals

- A case class with a `java.time.Duration` field encodes and decodes on the JVM, Scala.js, and Native without an extra import.

## Background

- Only the opt-in, JVM-only `JvmWeaver` had a codec. Elsewhere such a field was written as `{}` and failed to read back.
- Scala.js's `java.time` has `Duration` but no `Duration.parse`. It has no `LocalDateTime`, `OffsetDateTime`, or `ZonedDateTime`.

## Design

- Lane: Standard, pre-approved. It follows the `LocalTime` weaver.
- The format is the ISO-8601 string that `JvmWeaver` already writes, such as `PT1H30M`.
- One parser runs on every platform and reads what `Duration.parse` reads.
- `JvmWeaver.durationWeaver` stays and forwards to the shared weaver.

## Alternatives and Why Not?

- Share `LocalDateTime` and the other types too: Scala.js would need another time library, and Uni keeps its dependencies few. They stay in `JvmWeaver`.
