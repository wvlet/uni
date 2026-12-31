# Weaver

`Weaver[A]` reads and writes values of type `A` as MessagePack, JSON, or a
`Map[String, Any]`. You derive the codec once and pick the format at the call site.

The [HTTP client](../http/client) and [RPC](../http/rpc) use `Weaver` for JSON and
MessagePack. `Weaver` gets its type information from [Surface](./surface).

```scala
import wvlet.uni.weaver.Weaver

case class Person(name: String, age: Int) derives Weaver

val json = Weaver.toJson(Person("Alice", 30))   // {"name":"Alice","age":30}
val back = Weaver.fromJson[Person](json)         // Person(Alice,30)
```

## Deriving a Weaver

The compiler derives a `Weaver[A]` for case classes, enums, and sealed traits.
For types you own, add a `derives` clause. For other types, define a `given`:

```scala reset
// derives clause, for types you own
case class Person(name: String, age: Int) derives Weaver

// Weaver.of for an explicit given
given Weaver[Person] = Weaver.of[Person]
```

Most methods take the `Weaver[A]` as a `using` parameter.

## Serialization formats

The methods of the `Weaver` companion object find the `Weaver[A]` in scope:

```scala reset
import wvlet.uni.weaver.Weaver

case class User(name: String, age: Int) derives Weaver
val user = User("Alice", 30)

// JSON
val json: String = Weaver.toJson(user)
val u1: User     = Weaver.fromJson[User](json)

// MessagePack (compact binary)
val bytes = Weaver.weave(user)            // Array[Byte]
val u2    = Weaver.unweave[User](bytes)

// Map[String, Any], such as for YAML or HOCON parsers
val map: Map[String, Any] = Weaver.toMap(user)
val u3                     = Weaver.fromMap[User](map)
```

A `Weaver[A]` instance has the same methods, and a few more:

| Method | Direction | Format |
|--------|-----------|--------|
| `toJson(v)` / `fromJson(s)` | encode / decode | JSON string |
| `weave(v)` / `unweave(b)` | encode / decode | MessagePack `Array[Byte]` |
| `toMap(v)` / `fromMap(m)` | encode / decode | `Map[String, Any]` |
| `toMsgPack(v)` | encode | MessagePack `Array[Byte]` |
| `fromJSONValue(v)` | decode | parsed [`JSONValue`](./json) (no string roundtrip) |
| `pack(p, v, c)` / `unpack(u, c)` | encode / decode | low-level [MessagePack](./msgpack) packer/unpacker |

## Supported types

`Weaver` has codecs for these types on every platform:

- Primitives: `Int`, `Long`, `Short`, `Byte`, `Double`, `Float`, `Boolean`,
  `Char`, `String`, `BigInt`, `BigDecimal`. The text of a `BigInt` or `BigDecimal` can have up to
  10,000 digits, not counting the sign, the decimal point, and the exponent. Longer text is refused
- Value types: `UUID`, `java.time.Instant`, `java.time.LocalDate` (an ISO-8601 string
  such as `"2026-11-21"`), `java.time.LocalTime` (an ISO-8601 string such as `"09:30:15"`),
  `java.time.Duration` (an ISO-8601 string such as `"PT1H30M"`),
  [`ULID`](./utilities#ulid), [`ElapsedTime`](./utilities#elapsedtime),
  `scala.concurrent.duration.Duration`, `java.net.URI`
- Parsed JSON: a [`JSONValue`](./json), `JSONObject`, or `JSONArray` field holds the JSON as is.
  JSON null reads as `JSONNull`, or as `None` in an `Option[JSONValue]` field
- Collections: `Option`, `Seq`/`List`/`Vector`/`IndexedSeq`, `Set`, `Map`,
  `ListMap`, `Array`, `Either`, tuples
- Java collections: `java.util.List`, `java.util.Set`, `java.util.Map`
- Case classes with fields of the types above
- Enums and sealed traits (see [Enums and sealed traits](#enums-and-sealed-traits))

### JVM-only types

On the JVM, import `JvmWeaver.given` for JDK types that Scala.js or Scala Native doesn't have:

```scala
import wvlet.uni.weaver.codec.JvmWeaver.given
// adds: ZonedDateTime, OffsetDateTime, LocalDateTime,
//       java.io.File, java.net.URL, java.nio.file.Path,
//       java.util.Optional[A]
```

## Enums and sealed traits

An enum whose cases have no parameters encodes each case as its name:

```scala
enum Color derives Weaver:
  case Red, Green, Blue

Weaver.toJson(Color.Green)            // "Green"
Weaver.fromJson[Color](""""Blue"""")  // Color.Blue
```

A sealed trait encodes each case as an object with its fields and a discriminator field.
The default discriminator is `@type`:

```scala
sealed trait Shape derives Weaver
case class Circle(radius: Double)            extends Shape derives Weaver
case class Rectangle(w: Double, h: Double)   extends Shape derives Weaver
case object Unknown                          extends Shape derives Weaver

// Encode as the trait type to get the discriminator;
// Weaver.toJson(Circle(1.0)) uses Circle's own Weaver: {"radius":1.0}
Weaver.toJson[Shape](Circle(1.0))   // {"@type":"Circle","radius":1.0}
Weaver.toJson[Shape](Unknown)       // {"@type":"Unknown"}
```

A case without its own `derives Weaver` is derived with the trait. A case can refer back to
the trait through `Seq`, `Option`, or any other field type.

An enum with a case that has parameters uses the same discriminator format. Its cases without
parameters encode as `{"@type":"Name"}`:

```scala
enum Layout derives Weaver:
  case Empty
  case Split(children: Seq[Layout], sizes: Seq[Double])
  case Group(panels: Seq[String], active: Option[String])

Weaver.toJson[Layout](Layout.Split(Seq(Layout.Empty), Seq(1.0)))
// {"@type":"Split","children":[{"@type":"Empty"}],"sizes":[1.0]}
```

`Weaver.fromSurface` writes the same format. When reading, a case without parameters may also
be a plain string such as `"Empty"`. To change the discriminator, see [Configuration](#configuration).

## Configuration

Every method takes an optional last `WeaverConfig` argument. The default is `WeaverConfig()`:

| Field | Default | Effect |
|-------|---------|--------|
| `discriminatorFieldName` | `"@type"` | Field name of the case name in sealed-trait objects |
| `omitNoneFields` | `false` | Leave out `Option` fields that are `None` instead of writing `null`. Decoding reads both |
| `packBytesAsBinary` | `false` | Pack `Array[Byte]` as raw MessagePack binary instead of an array of numbers. Decoding reads both. Leave it off for JSON |

```scala
import wvlet.uni.weaver.WeaverConfig

val config = WeaverConfig().withDiscriminatorFieldName("type")
Weaver.toJson[Shape](Circle(1.0), config)  // {"type":"Circle","radius":1.0}
```

## Runtime weavers from Surface

When you have only a [`Surface`](./surface), build a `Weaver` at runtime:

```scala
import wvlet.uni.weaver.Weaver
import wvlet.uni.surface.Surface

val surface = Surface.of[Person]
val weaver  = Weaver.fromSurface(surface)   // Weaver[?]
```

`fromSurface` supports recursive types such as `class Tree(children: List[Tree])`. For a type
it doesn't support, it writes an empty object and loses the value. Reading such a value fails
with an `IllegalArgumentException` that names the type, unless the value is null. A derived
weaver treats a field without a `Weaver` the same way. To detect that case, call
`Weaver.fromSurfaceOpt(surface)`. It returns `None` when any part of the type is unsupported.

## Custom weavers

To control the encoding of a type, such as an opaque type, define a `given Weaver[A]`.
Implement `pack` and `unpack` with the [MessagePack](./msgpack) packer and unpacker:

```scala
import wvlet.uni.weaver.{Weaver, WeaverConfig, WeaverContext}
import wvlet.uni.msgpack.spi.{Packer, Unpacker}

opaque type Email = String

given Weaver[Email] with
  def pack(p: Packer, v: Email, config: WeaverConfig): Unit =
    p.packString(v)
  def unpack(u: Unpacker, context: WeaverContext): Unit =
    context.setObject(u.unpackString)
```

Derived weavers use the custom weaver in scope, so a case class with an `Email` field uses it.

A weaver that reads the elements of an array or map with other weavers gets a context for each
element from `context.newChild`. It counts the levels, so deeply nested input fails with a
`MessageException` instead of overflowing the stack. Arrays and maps can nest 512 levels deep.

## Cross-platform support

`Weaver` works on the JVM, Scala.js, and Scala Native with the same types. Only the `JvmWeaver`
types are JVM-only.
