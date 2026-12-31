# Compression

`Zstd` and `Gzip` compress byte arrays and files with no extra dependency. Parquet, Arrow, and
other formats use more codecs, listed [below](#codecs-by-format).

| API | JVM | Node.js | Browser | Native |
|-----|-----|---------|---------|--------|
| `Zstd`, byte arrays | Yes | Yes | Yes | Yes |
| `Zstd`, files | Yes | Yes | No | Yes |
| `Gzip`, byte arrays and files | Yes | Yes | No | Yes |

## Zstandard

`Zstd` works on every platform. In browsers, it compresses byte arrays only.

```scala
import wvlet.uni.io.Zstd

// In-memory compression, with an optional level from 1 (fastest) to 22 (default: 3)
val data = "hello world".getBytes("UTF-8")
val zstdData = Zstd.compress(data, level = 9)
val restored = Zstd.decompress(zstdData)

// Set the largest decompressed size to accept (default: 256 MiB)
val limited = Zstd.decompress(zstdData, maxSize = 64 * 1024 * 1024)

// Files readable and writable with the zstd command. Whole files are held in memory
Zstd.compressFile("data.json", "data.json.zst")
Zstd.decompressFile("data.json.zst", "data.json")
```

Levels 10 to 22 compress as level 9. Decompression reads all frames of the input and verifies
their checksums. `compress` writes no checksum. Data over `maxSize` fails with
`ZstdSizeLimitException`. Malformed data and frames that need a dictionary fail with
`ZstdException`, the parent class, which is an `IOException`.

## Gzip

```scala reset
import wvlet.uni.io.Gzip

// In-memory compression
val data = "hello world".getBytes("UTF-8")
val gzipped = Gzip.compress(data)
val fast = Gzip.compress(data, level = 1)  // 1 (fastest) to 9 (smallest), 6 by default
val original = Gzip.decompress(gzipped)

// Files: streamed on the JVM and Native, and read whole on Node.js
Gzip.compressFile("large.txt", "large.txt.gz")
Gzip.decompressFile("large.txt.gz", "large.txt")
```

For untrusted data, pass a size limit: `Gzip.decompress(data, maxSize)`. Data over the limit and corrupt data fail with an `IOException`.
`compressFile` and `decompressFile` can't write a file onto itself: they fail with an `IOOperationException` and keep the file.

## Codecs by format

These codecs are built into Uni. Readers detect the codec, and writers take it as an option.

| Codec | Parquet | Arrow IPC (write) | Iceberg Avro metadata (read) |
|-------|---------|-------------------|------------------------------|
| Zstandard | Read, write | Yes | Yes |
| Snappy | Read, write (default) | No | Yes |
| LZ4 | Read, write as `LZ4_RAW`, and read the deprecated `LZ4` | LZ4 frames | No |
| Gzip, DEFLATE | Gzip: read, and write except in browsers | No | DEFLATE |
| Brotli | Read | No | No |

Elsewhere:

- [MPC1 files](/cloud/plazma) use gzip by default, or no compression.
- [HTTP servers](/http/server#request-decompression) decode gzip and deflate request bodies.

See [Parquet](/cloud/parquet) and [Arrow IPC](/cloud/arrow) for their compression options.
