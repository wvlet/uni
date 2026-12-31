# MessagePack

`wvlet.uni.msgpack` reads and writes [MessagePack](https://msgpack.org/), a binary format that is
smaller than JSON. Use the packer and unpacker for a custom wire format. To serialize case
classes, use [Weaver](./weaver).

## Basic usage

### Packing data

```scala
import wvlet.uni.msgpack.spi.MessagePack

// Create a packer
val packer = MessagePack.newPacker()

// Pack primitive values
packer.packString("Alice")
packer.packInt(30)
packer.packBoolean(true)

// Get the bytes
val bytes = packer.toByteArray
```

### Unpacking data

```scala
// Create an unpacker
val unpacker = MessagePack.newUnpacker(bytes)

// Unpack in the same order
val name = unpacker.unpackString  // "Alice"
val age = unpacker.unpackInt       // 30
val active = unpacker.unpackBoolean // true
```

## Packing arrays and maps

### Arrays

```scala reset
val packer = MessagePack.newPacker()

// Pack array header with size
packer.packArrayHeader(3)
packer.packInt(1)
packer.packInt(2)
packer.packInt(3)
```

### Maps

```scala reset
val packer = MessagePack.newPacker()

// Pack map header with size
packer.packMapHeader(2)
packer.packString("name")
packer.packString("Alice")
packer.packString("age")
packer.packInt(30)
```

## Unpacking arrays and maps

### Arrays

```scala reset
val unpacker = MessagePack.newUnpacker(bytes)

val size = unpacker.unpackArrayHeader
val items = (0 until size).map(_ => unpacker.unpackInt)
```

### Maps

```scala reset
val unpacker = MessagePack.newUnpacker(bytes)

val size = unpacker.unpackMapHeader
val map = (0 until size).map { _ =>
  val key = unpacker.unpackString
  val value = unpacker.unpackInt
  key -> value
}.toMap
```

## Supported types

| Type | Pack method | Unpack method |
|------|-------------|---------------|
| Boolean | `packBoolean` | `unpackBoolean` |
| Int | `packInt` | `unpackInt` |
| Long | `packLong` | `unpackLong` |
| Float | `packFloat` | `unpackFloat` |
| Double | `packDouble` | `unpackDouble` |
| String | `packString` | `unpackString` |
| Binary | `packBinaryHeader`, then write the bytes | `unpackBinaryHeader`, then read the bytes |
| Nil | `packNil` | `unpackNil` |

## Case classes

To serialize case classes, derive a [Weaver](./weaver):

```scala
import wvlet.uni.weaver.Weaver

case class User(name: String, age: Int) derives Weaver

// Serialize to MessagePack bytes
val userBytes = Weaver.weave(User("Alice", 30))

// Deserialize from bytes
val user = Weaver.unweave[User](userBytes)
```
