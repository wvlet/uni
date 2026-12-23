# Canvas (off-heap memory)

`wvlet.uni.canvas.Canvas` is a memory buffer addressed by `Long` offsets. It can be larger than
the 2 GB limit of `Array[Byte]`. An off-heap canvas lives outside the managed heap, so it doesn't
count toward `-Xmx` on the JVM, and `close()` frees it at once.

The API is the same on the JVM, Scala.js, and Scala Native.

```scala
import wvlet.uni.canvas.Canvas
import wvlet.uni.control.Control

// withResource frees the memory when the block ends, even if it throws
Control.withResource(Canvas.newOffHeapCanvas(1024)) { c =>
  c.writeInt(0, 10)
  c.writeLongBigEndian(8, 1234L)
  c.readInt(0)           // 10
  c.readLongBigEndian(8) // 1234

  // Copy a column of values in one call
  c.writeLongs(16, Array(1L, 2L, 3L), 0, 3)
  val values = Array.ofDim[Long](3)
  c.readLongs(16, values, 0, 3) // values: 1, 2, 3
}
```

## Creating canvases

| Factory | Memory |
|---------|--------|
| `Canvas.newOffHeapCanvas(size: Long)` | Off-heap memory with unspecified contents (see [Allocation speed](#allocation-speed)). Free it with `close()` |
| `Canvas.newCanvas(size: Int)` | A new zero-filled heap byte array |
| `Canvas.wrap(bytes)`, `Canvas.wrap(bytes, offset, length)` | An existing byte array, without copying |
| `Canvas.wrap(byteBuffer)` | The remaining bytes of a `ByteBuffer`, without copying (see [Wrapping a ByteBuffer](#wrapping-a-bytebuffer)) |

`canvas.slice(offset, length)` returns a view that shares memory with its parent. Closing any
view frees the memory for all of them.

### Wrapping a ByteBuffer

`Canvas.wrap(byteBuffer)` shares the memory of the buffer. The memory stays with the buffer, so
`close()` doesn't free or unmap it.

| Platform | Supported buffers |
|----------|-------------------|
| JVM | Array-backed, direct, memory-mapped, and read-only buffers |
| Scala.js | Array-backed buffers, and writable buffers over an `ArrayBuffer` |
| Scala Native | Array-backed buffers, which include those of `ByteBuffer.allocateDirect` |

Other buffers throw `IllegalArgumentException`, and so does writing to a canvas over a read-only
buffer. To read a file on the JVM without copying it to the heap, map it and wrap the buffer:

```scala
import java.nio.channels.FileChannel
import java.nio.channels.FileChannel.MapMode
import java.nio.file.Path
import wvlet.uni.canvas.Canvas
import wvlet.uni.control.Control

def firstInt(path: Path): Int =
  Control.withResource(FileChannel.open(path)) { ch =>
    Canvas.wrap(ch.map(MapMode.READ_ONLY, 0, ch.size())).readInt(0)
  }
```

## Reading and writing

- `readByte`, `readShort`, `readInt`, `readLong`, `readFloat`, `readDouble`, `readBoolean`, and
  the matching `write*` methods take a `Long` offset.
- Multi-byte values use little-endian byte order on every platform. `readIntBigEndian`,
  `writeLongBigEndian`, and the other `*BigEndian` methods use network byte order.
- `readBytes` and `writeBytes` copy to and from byte arrays and other canvases. `toByteArray`
  copies a whole canvas (up to 2 GB).
- `readShorts`, `readInts`, `readLongs`, `readFloats`, `readDoubles`, and the matching `write*`
  methods copy a run of little-endian values to and from a primitive array in one call. Use them
  to move a column of values.
- `fill(offset, length, value)` sets a range to one byte value, and `fill(value)` sets the whole
  canvas. Call `fill(0)` when you need zeros.
- An access outside the canvas throws `IndexOutOfBoundsException`. An access to an off-heap canvas
  after `close()` throws `IllegalStateException`.

## Managing off-heap memory

`OffHeapMemoryAllocator` tracks the memory that its canvases still hold. `Canvas.newOffHeapCanvas`
uses `OffHeapMemoryAllocator.default`. To free a group of canvases together, create your own
allocator:

```scala
import wvlet.uni.canvas.OffHeapMemoryAllocator

val allocator = OffHeapMemoryAllocator()
val a = allocator.newCanvas(4096)
val b = allocator.newCanvas(4096)
allocator.allocatedMemorySize // 8192
a.close()
allocator.allocatedMemorySize // 4096
allocator.close()             // frees b and anything else still open
```

## Allocation speed

The contents of a new off-heap canvas are unspecified. They may be zeros or bytes left by earlier
use of the memory. Write before you read, or call `fill(0)`.

On the JVM, `newOffHeapCanvas` skips zero-filling only when the JVM runs with
`--enable-native-access=ALL-UNNAMED` (or names the module that holds Uni). Set
`-Dwvlet.uni.canvas.useMalloc=false` to always zero-fill.

Closing an off-heap canvas on the JVM costs more than taking a `slice`. If you allocate and free
many small buffers, allocate a few large canvases and hand out `slice`s of them. Keep that pool in
your application, where you know the sizes and the memory budget.

## Platforms

| Platform | Off-heap canvas | Freed without `close()` |
|----------|-----------------|-------------------------|
| JVM | Yes | Yes, after GC |
| Scala.js | Yes | Yes, after GC |
| Scala Native | Yes | No. Call `close()`, or close the allocator |

On Scala Native, don't close a canvas while another thread still reads or writes it. Native can
then read freed memory.

Close canvases explicitly, with `Control.withResource` or a `Resource` from `wvlet.uni.control`.
Freeing after GC runs only when the GC finds the canvas unreachable, which can be much later.
