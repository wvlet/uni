# Utilities

`wvlet.uni.util` has ID generators and value types that parse and print sizes, counts, and durations in human-readable form. All of them work on the JVM, Scala.js, and Scala Native.

## UUIDv7

`UUIDv7` generates time-ordered UUIDs (RFC 9562). Use it for internal IDs. Each ID holds a Unix timestamp in milliseconds, IDs sort in creation order, and `toBase62` encodes an ID in 22 characters.

```scala
import wvlet.uni.util.UUIDv7

// Generate a new UUIDv7
val id = UUIDv7.newUUIDv7()
println(id)  // e.g., "019078e5-3f6a-7b1c-8d4e-2f9a0b1c3d5e"

// Compact 22-character Base62 representation (URL-safe, sort-order preserving)
val short: String = id.toBase62  // e.g., "0K9mFb3xYz1Qw5Rv8NpJ2a"

// Parse back from Base62
val recovered = UUIDv7.fromBase62(short)
```

### Timestamps and conversion

```scala reset
val id = UUIDv7.newUUIDv7()

// Extract timestamp
val millis: Long = id.timestamp

// Convert to/from java.util.UUID
val uuid: java.util.UUID = id.toUUID
val back: UUIDv7 = UUIDv7.fromUUID(uuid)

// Parse from standard UUID string
val parsed = UUIDv7.fromString("019078e5-3f6a-7b1c-8d4e-2f9a0b1c3d5e")
```

### Custom generator

```scala reset
// Create an independent generator, such as for tests
val gen = UUIDv7.createGenerator()
val id = gen.newUUIDv7()

// With a custom random source
val gen2 = UUIDv7.createGenerator(new scala.util.Random(42))
```

## UUIDv4

`UUIDv4.newUUID()` generates a random UUID from the secure random generator of the platform. Use it for IDs that must not reveal creation time or order. In code that also runs on Scala Native, use it in place of `java.util.UUID.randomUUID()`, which does not link there.

```scala reset
import wvlet.uni.util.UUIDv4

val id: java.util.UUID = UUIDv4.newUUID()
```

## Runtimes without a crypto source

`ULID`, `UUIDv7`, `UUIDv4`, and `NanoId` draw from the secure random generator of the platform. Browsers and current Node.js versions always have one. On a JavaScript runtime with neither `crypto.getRandomValues` nor the Node.js `crypto` module, generating an ID throws an `UnsupportedOperationException` instead of returning a predictable one. Parsing IDs still works. If predictable IDs are acceptable there, call `ULID.useNonSecureRandomULIDGenerator` or pass a `Random` to `UUIDv7.createGenerator`.

## Base62

`Base62` encodes a 128-bit value as a 22-character, URL-safe string in the `0-9A-Za-z` alphabet. The encoded strings sort in the same order as the values. For UUIDv7 IDs, call `UUIDv7.toBase62` and `UUIDv7.fromBase62`.

```scala reset
import wvlet.uni.util.{Base62, UUIDv7}

// Most common usage: via UUIDv7
val id = UUIDv7.newUUIDv7()
val encoded: String = id.toBase62                           // 22 chars
val decoded: UUIDv7 = UUIDv7.fromBase62(encoded)

// Encode / decode raw 128-bit values
val raw: String = Base62.encode128bits(0x0123456789abcdefL, 0xfedcba9876543210L)
val (hi, low): (Long, Long) = Base62.decode128bits(raw)

// Validate
Base62.isValid("0K9mFb3xYz1Qw5Rv8NpJ2a")  // true
```

## CrockfordBase32

`CrockfordBase32` encodes values in [Crockford's Base32](https://www.crockford.com/base32.html), the case-insensitive alphabet that [ULID](#ulid) uses. It leaves out `I`, `L`, `O`, and `U`, which readers confuse with other characters.

```scala reset
import wvlet.uni.util.CrockfordBase32

// Encode / decode a 128-bit value (26 characters)
val s: String = CrockfordBase32.encode128bits(hi = 0x0123456789abcdefL, low = 0xfedcba9876543210L)
val (hi, low): (Long, Long) = CrockfordBase32.decode128bits(s)

// Decode a 48-bit value (e.g. a ULID timestamp prefix)
val millis: Long = CrockfordBase32.decode48bits("01ARZ3NDEK")

// Validate
CrockfordBase32.isValidBase32("01arz3ndektsv4rrffq69g5fav")  // true
```

To generate IDs, use [ULID](#ulid) or [Base62](#base62) instead.

## NanoId

`NanoId` generates short, URL-safe random IDs with no time order. Use it for user-facing tokens, short links, or external keys that map to an internal UUIDv7.

```scala reset
import wvlet.uni.util.NanoId

// Generate a default NanoId (21 chars, A-Za-z0-9_-)
val id: String = NanoId.generate()  // e.g., "V1StGXR8_Z5jdHi6B-myT"

// Custom size
val short = NanoId.generate(10)

// Custom alphabet and size
val hex = NanoId.generate("0123456789abcdef", 32)
```

::: tip Choosing IDs
Use UUIDv7 as the internal primary key. For user-facing URLs and APIs, do one of these:
- Show the UUIDv7 in Base62 form.
- Generate a NanoId as an external key, and keep a mapping to the internal UUIDv7.
:::

## ULID

`ULID` generates 128-bit, sortable IDs as 26-character Crockford Base32 strings. For new projects, use UUIDv7.

```scala reset
import wvlet.uni.util.ULID

// Generate a new ULID
val id = ULID.newULID
println(id)  // e.g., "01arz3ndektsv4rrffq69g5fav"
```

`ULID.fromString` parses an ID, `epochMillis` returns its timestamp, and `toUUID` converts it to a `java.util.UUID`.

## PrefixedULID

`PrefixedULID` adds a type prefix to a [ULID](#ulid), such as `user:01arz3ndektsv4rrffq69g5fav`. The string form is `<prefix>:<ulid>`. Values sort by prefix, then by the ULID timestamp.

```scala reset
import wvlet.uni.util.PrefixedULID

// Generate
val id: PrefixedULID = PrefixedULID.newPrefixedULID("user")
println(id)                    // "user:01arz3ndektsv4rrffq69g5fav"

// Access parts
id.prefix                      // "user"
id.ulid                        // the underlying ULID

// Parse back (splits on the last ':' so prefixes may contain ':')
val parsed = PrefixedULID.fromString("user:01arz3ndektsv4rrffq69g5fav")
```

## DataSize

`DataSize` parses, converts, and prints data sizes such as `"128MB"`.

```scala reset
import wvlet.uni.util.DataSize

// Parse from string
val size = DataSize("128MB")

// Create from bytes
val fromBytes = DataSize(1073741824L)  // 1GB

// Auto-select best unit
val succinct = DataSize.succinct(1536000L)
println(succinct)  // "1.46MB"
```

### Unit conversion

```scala reset
val size = DataSize("2.5GB")

size.toBytes                              // 2684354560L
size.valueOf(DataSize.MEGABYTE)           // 2560.0
size.convertTo(DataSize.MEGABYTE)         // DataSize(2560.0, MEGABYTE)
size.mostSuccinctDataSize                 // DataSize(2.5, GIGABYTE)
```

The units are `B`, `kB`, `MB`, `GB`, `TB`, and `PB`, in steps of 1,024.

## Count

`Count` parses, converts, and prints large numbers such as `"1.5M"`.

```scala reset
import wvlet.uni.util.Count

// Parse from string
val count = Count("1.5M")

// Auto-select best unit
val succinct = Count.succinct(1500000L)
println(succinct)  // "1.50M"

// Raw value
count.toLong  // 1500000L
```

### Unit conversion

```scala reset
val count = Count(2500000L)

count.mostSuccinctCount                // Count(2.50, MILLION)
count.convertTo(Count.THOUSAND)        // Count(2500, THOUSAND)
count.valueOf(Count.MILLION)           // 2.5
```

The unit symbols are `K`, `M`, `B`, `T`, and `Q`, in steps of 1,000.

## ElapsedTime

`ElapsedTime` parses, converts, and prints durations such as `"30s"`.

```scala reset
import wvlet.uni.util.ElapsedTime

// Parse from string
val duration = ElapsedTime("5ms")
val timeout  = ElapsedTime("30s")
val window   = ElapsedTime("2.5h")

// Create from measurements
val fromNanos  = ElapsedTime.succinctNanos(1500000L)
println(fromNanos)   // "1.50ms"

val fromMillis = ElapsedTime.succinctMillis(3600000L)
println(fromMillis)  // "1.00h"

// Measure elapsed time
val start = System.nanoTime()
// ... do work ...
val elapsed = ElapsedTime.nanosSince(start)
println(elapsed)  // e.g., "42.30ms"
```

### Unit conversion

```scala reset
val duration = ElapsedTime("90s")

duration.toMillis                                       // 90000.0
duration.valueIn(java.util.concurrent.TimeUnit.MINUTES) // 1.5
duration.convertToMostSuccinctTimeUnit                  // ElapsedTime(1.50, MINUTES)
```

The unit symbols are `ns`, `us`, `ms`, `s`, `m`, `h`, and `d`.

## StopWatch

`StopWatch` measures elapsed time. It starts when you create it and reports seconds as a `Double`.

```scala reset
import wvlet.uni.util.StopWatch

val sw = StopWatch()
// ... do work ...
val seconds: Double = sw.getElapsedTime   // elapsed since creation/reset

sw.stop                                   // pause; returns the last interval
sw.resume                                 // continue measuring
sw.reset                                  // restart from zero
println(sw.reportElapsedTime)             // e.g. "0.42 sec."
```

## Timer

To compare code blocks in a micro-benchmark, extend the `Timer` trait and wrap the code in `time` and nested `block` calls. `repeat` runs the blocks several times. The returned `TimeReport` holds the total and per-block timings.

```scala reset
import wvlet.uni.util.Timer

class Benchmark extends Timer:
  val report = time("search", repeat = 10) {
    block("linear") {
      // candidate A
    }
    block("binary") {
      // candidate B
    }
  }

  // Inspect per-block statistics
  report("linear").average   // average seconds over the repeats
  report("binary").min       // min / max / median / elapsedSeconds also available

val b = Benchmark()
println(b.report)            // formatted multi-line timing report
```
