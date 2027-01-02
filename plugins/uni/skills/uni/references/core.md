# Uni core snippets

Object wiring, logging, JSON, retry, and MCP servers. Each snippet compiles against the
current `uni` release.

## Object wiring with lifecycle (Design)

Dependencies are constructor parameters. `build` starts a session, runs the
body, then calls shutdown hooks.

```scala
import wvlet.uni.design.Design
import wvlet.uni.log.LogSupport

case class DbConfig(url: String)

class Db(config: DbConfig) extends LogSupport:
  def query(sql: String): Seq[String] =
    debug(s"query ${config.url}: ${sql}")
    Seq.empty
  def close(): Unit = info("closed")

class UserRepo(db: Db):
  def names: Seq[String] = db.query("select name from users")

val design = Design.newDesign
  .bindInstance[DbConfig](DbConfig("jdbc:duckdb:"))
  .bindSingleton[Db]
  .onShutdown(_.close())
  .bindSingleton[UserRepo]

design.build[UserRepo] { repo =>
  repo.names
}
```

## JSON / MessagePack (Weaver)

```scala
import wvlet.uni.weaver.Weaver
import wvlet.uni.json.JSON

case class Person(id: Int, name: String, tags: Seq[String] = Seq.empty) derives Weaver

val json: String = Weaver.toJson(Person(1, "leo"))
val p: Person    = Weaver.fromJson[Person](json)
val tree         = JSON.parse(json) // untyped JSONValue
```

## YAML and frontmatter

`YAML` parses YAML 1.2 into the same `JSONValue` tree, so any `derives Weaver` type decodes
from YAML too. Missing fields take their defaults. To edit a YAML file in place, use
`YAML.parseDocument`: `set`/`remove` by path (`String` keys, `Int` indexes) and `toYaml` keep
comments, quoting, and layout, rewriting only changed values. For a `---`-separated stream, use
`YAML.parseDocuments`, edit one `YAMLDocument`, and write all of them back with
`YAML.writeStream`. `Frontmatter.parse(md).update(json).toText` keeps comments and layout too, but
`json` is the whole new header: keys missing from it are removed.

```scala
import wvlet.uni.text.yaml.{Frontmatter, YAML}

val fromYaml: Person = YAML.fromYaml[Person]("id: 2\nname: yui\ntags: [admin]")
val docs             = YAML.parseAll("a: 1\n---\nb: 2") // Seq[JSONValue], one per document

case class SkillHeader(name: String, description: String = "") derives Weaver

val md     = "---\nname: review\n---\n# Body\n"
val header = Frontmatter.parse(md).as[SkillHeader] // SkillHeader(review, "")
val mdBody = Frontmatter.parse(md).body            // "# Body\n"

val edited = YAML
  .parseDocument("# Server\nport: 8080  # default\nold: x\n")
  .set(Seq("port"), 9090)
  .remove(Seq("old"))
  .toYaml // "# Server\nport: 9090  # default\n"
val stream  = YAML.parseDocuments("a: 1\n---\n# b\nb: 2\n")
val newStream = YAML.writeStream(stream.updated(1, stream(1).set(Seq("b"), 3)))
// "a: 1\n---\n# b\nb: 3\n"
val newMd = Frontmatter.parse(md).update(JSON.parse("""{"name":"review-pr"}""")).toText
// "---\nname: review-pr\n---\n# Body\n"
```

## Markdown

`Markdown.toHtml` renders CommonMark with GitHub Flavored Markdown extensions (tables, task
lists, strikethrough, autolinks, footnotes). Raw HTML is escaped and `javascript:` links are dropped unless
you pass `MarkdownConfig().withRawHtml(true)` for trusted input. A leading `---` YAML header is
read in the same pass into `frontmatter` and not rendered. For strict CommonMark, use
`MarkdownConfig().withGfm(false).withFrontmatter(false)`. `doc.toMarkdown` writes the document back: unchanged nodes print their source
byte for byte (whitespace, `\r\n`, frontmatter), and nodes changed with `copy` are rewritten in
their original style. A changed `frontmatter` is written back too, keeping the header's comments.

```scala
import wvlet.uni.text.markdown.{Block, Inline, Markdown, MarkdownConfig}

val html    = Markdown.toHtml("# Notes\n\n- [x] done\n- [ ] todo")
val trusted = Markdown.toHtml("<kbd>Ctrl</kbd>", MarkdownConfig().withRawHtml(true))
val titles  = Markdown.parse("# A\n## B").blocks.collect { case Block.Heading(_, inlines, _) =>
  Inline.plainText(inlines)
}

case class Post(title: String, tags: Seq[String] = Nil) derives Weaver
val post = Markdown.parse("---\ntitle: Hello\n---\nThe *body*\n")
val meta = post.frontmatterAs[Post] // Post(Hello, List())
val postHtml = post.toHtml()        // <p>The <em>body</em></p>
val tasks = Markdown.parse("- [ ] write docs\n")
val done = tasks.copy(blocks = tasks.blocks.map {
  case l: Block.ListBlock => l.copy(items = l.items.map(_.copy(checked = Some(true))))
  case b                  => b
})
val written = done.toMarkdown       // "- [x] write docs\n"
```

## Cron schedules

`Cron.parse` reads 5-field Unix expressions (or 6 with leading seconds), names (`JAN`, `MON`),
steps, `?`, and macros such as `@daily`. When both day-of-month and day-of-week are restricted,
either one matches (Vixie cron). `next` reads the fields in UTC or a fixed `UtcOffset`; Scala.js
has no `ZoneId`, so resolve a named zone to its current offset first. `toString` returns the
source text, and invalid input throws `TextParseException` with the column.

```scala
import wvlet.uni.text.cron.{Cron, UtcOffset}
import java.time.Instant

val cron  = Cron.parse("30 9 * * MON-FRI")
val after = Instant.parse("2026-10-30T12:00:00Z")
val next  = cron.next(after)                       // 2026-11-02T09:30:00Z
val week  = cron.nextN(after, 5)
val local = cron.next(after, UtcOffset.ofHours(9)) // 09:30 in +09:00
val text  = cron.describe                          // At 09:30, Monday through Friday
```

## Zstandard compression

```scala
import wvlet.uni.io.Zstd

val packed   = Zstd.compress("hello".getBytes("UTF-8"), level = 9) // 1 to 22; 3 by default
val unpacked = Zstd.decompress(packed, maxSize = 64 * 1024 * 1024) // ZstdSizeLimitException above it
```

## CSV and TSV

`CSV.read[A]` maps columns to fields by header name, and Weaver converts each text value to the
field type. An unquoted empty field is missing, so the field takes its default or `None`; a quoted
`""` is an empty string. `TSV` uses backslash escapes (`\t`, `\n`, `\\`) and `\N` for missing
values, as PostgreSQL `COPY` does; `TSV.quoted` reads spreadsheet TSV. Malformed input throws
`TextParseException` with the line and column; a bad header name or a row that can't be decoded
gives only the line.

```scala
import wvlet.uni.text.csv.{CSV, CSVReader, TSV}
import wvlet.uni.io.IOPath

case class Member(name: String, age: Int, email: Option[String] = None) derives Weaver

val members = CSV.read[Member]("name,age,email\nAlice,30,a@example.com\nBob,25,\n")
val cells   = CSV.parse("a,b\n1,\"x, y\"\n")         // Seq(Vector(a, b), Vector(1, x, y))
val csvText = CSV.withFormulaEscape().write(members)  // header from the field names
val semi    = CSV.withDelimiter(';').noHeader().read[Member]("Carol;41;\n")
val tsvRows = TSV.parse("a\tb\nx\\ty\t\\N\n")        // Seq(Vector(a, b), Vector(x\ty, ""))
```

`readFile` streams a file row by row. For bytes from S3
or HTTP, pass `CSVReader.decodeUTF8(chunks)` to `CSV.reader[A]`. Close the reader if you stop early:

```scala skip
val reader = CSV.readFile[Member](IOPath.parse("members.csv"))
try reader.take(10).foreach(println)
finally reader.close()
```

## Persisted settings (SettingStore)

An `RxVar` saved as `{"version", "state"}` JSON on every change: `~/.config/<app>/<fileName>` (or under `$XDG_CONFIG_HOME`) on
the JVM, Native, and Node.js, and `localStorage` in a browser. Missing fields take case-class
defaults (and the starting value is built from them; `withDefault(v)` overrides it); raise `withVersion` and convert old JSON in `withMigrate` when renaming fields.

```scala
import wvlet.uni.util.settings.{InMemoryStoreBackend, SettingLocation, SettingStore}

case class AppSettings(theme: String = "light", fontSize: Int = 14) derives Weaver

val settings = SettingStore.of[AppSettings].withAppName("my-app").load()
settings.update(_.copy(theme = "dark"))
val fontSize = settings.map(_.fontSize) // derived Rx, like a zustand selector

// Other locations: OSConfig, Project(dir), Directory(path); in tests, use an in-memory backend
val osConfig = SettingStore
  .of[AppSettings]
  .withAppName("my-app")
  .withLocation(SettingLocation.OSConfig)
  .load()
val inTest = SettingStore
  .of[AppSettings]
  .withAppName("my-app")
  .withBackend(InMemoryStoreBackend())
  .load()
```

## Off-heap memory (Canvas)

A `Canvas` takes `Long` offsets, so it can exceed 2 GB. Free off-heap memory with `close()`;
Scala Native frees it only then. New off-heap memory is not zero-filled when the JVM runs with
`--enable-native-access=ALL-UNNAMED` (Uni then uses `malloc`), so write before reading or call
`fill(0)`. Allocate large canvases and `slice` them rather than allocating many small ones.

```scala
import wvlet.uni.canvas.{Canvas, OffHeapMemoryAllocator}
import wvlet.uni.control.Control

val allocator = OffHeapMemoryAllocator()
// Closes the canvas when the block ends; prefer it over scala.util.Using
Control.withResource(allocator.newCanvas(1024)) { c =>
  c.writeInt(0, 42)          // little-endian
  c.writeLongBigEndian(8, 7L)
  c.fill(16, 8, 0)           // clear bytes [16, 24)
  val view = c.slice(0, 16)  // shares memory with c
  assert(view.readInt(0) == 42)
}
assert(allocator.allocatedMemorySize == 0L)

val heap = Canvas.wrap(Array.ofDim[Byte](8)) // heap canvas over an existing array
```

`Canvas.wrap(byteBuffer)` also shares the memory of direct and memory-mapped buffers on the JVM,
and of `ArrayBuffer`-backed ones on Scala.js. The buffer keeps owning the memory, so `close()`
doesn't free or unmap it.

## Retry

```scala
import wvlet.uni.control.Retry
import wvlet.uni.http.{Http, Request}

val body: String = Retry.withBackOff(maxRetry = 5).run {
  Http.client.newSyncClient.send(Request.get("https://example.com/")).contentAsString.getOrElse("")
}

// Retry with jitter for up to 1 hour, instead of the default 3 calls
val patient = Retry.withJitter(maxIntervalMillis = 30000).withMaxElapsedMillis(60 * 60 * 1000)
```

`withMaxElapsedMillis` replaces the `maxRetry` set before it. Call `withMaxRetry` after it to apply
both limits. On Scala.js, use `runAsyncWithContext`, since `run` can't
wait between calls there.

## MCP server over stdio

Public methods of the trait become MCP tools. Parameters and results go through
Weaver, so case classes work.

```scala
import wvlet.uni.ai.mcp.MCP
import wvlet.uni.surface.description

case class Forecast(city: String, temperature: Double)

trait WeatherService:
  @description("Return the current forecast for a city")
  def forecast(@description("City name") city: String): Forecast

class WeatherServiceImpl extends WeatherService:
  def forecast(city: String): Forecast = Forecast(city, 22.5)

@main def weatherMcp(): Unit = MCP.server
  .withName("weather")
  .withVersion("0.1.0")
  .withTools[WeatherService](WeatherServiceImpl())
  .serveStdio()
```
