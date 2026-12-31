# Markdown

`wvlet.uni.text.markdown` parses [CommonMark](https://spec.commonmark.org/0.31.2/) with the [GitHub Flavored Markdown](https://github.github.com/gfm/) extensions, and renders it to HTML. It runs on the JVM, Scala.js, and Scala Native, and passes the examples of the CommonMark 0.31.2 spec and the GFM extensions.

## Render HTML

```scala
import wvlet.uni.text.markdown.Markdown

Markdown.toHtml("""# Release notes

- [x] Add a **YAML** parser
- [ ] Add a cron parser
""")
// <h1>Release notes</h1>
// <ul>
// <li><input checked="" disabled="" type="checkbox"> Add a <strong>YAML</strong> parser</li>
// <li><input disabled="" type="checkbox"> Add a cron parser</li>
// </ul>
```

The output follows the CommonMark reference renderer.

## Safe by default

By default, `Markdown.toHtml` is safe for user-written text:

- Raw HTML (`<script>`, `<b>`, HTML blocks) is escaped and shown as text.
- Links and images with `javascript:`, `vbscript:`, `file:`, or `data:` URLs get an empty URL. Images keep `data:image/png`, `gif`, `jpeg`, and `webp` URLs.

For trusted input, such as your own docs, pass raw HTML and every URL through:

```scala
import wvlet.uni.text.markdown.MarkdownConfig

Markdown.toHtml("Press <kbd>Ctrl</kbd>", MarkdownConfig().withRawHtml(true))
// <p>Press <kbd>Ctrl</kbd></p>
```

Block containers, emphasis, and links nest at most 100 levels, so malicious input can't overflow the stack. Deeper markers are read as plain text.

## Options

| Option | Default | Description |
|--------|---------|-------------|
| `withRawHtml(Boolean)` | `false` | Pass raw HTML and all link URLs through. Use it for trusted input only |
| `withGfm(Boolean)` | `true` | Enable tables, task lists, strikethrough (`~~x~~`), [footnotes](#footnotes), and extended autolinks such as `www.example.com`, `https://...`, and emails. With `false`, the parser follows CommonMark only |
| `withFrontmatter(Boolean)` | `true` | Read a leading YAML header into `frontmatter`. See [Frontmatter](#frontmatter) |
| `withSmartPunctuation(Boolean)` | `false` | Turn straight quotes into curly ones, `--` and `---` into dashes, and `...` into an ellipsis |

With smart punctuation, code, URLs, and escaped characters such as `\"` keep their text:

```scala
Markdown.toHtml("\"It's 5--6 days...\"", MarkdownConfig().withSmartPunctuation(true))
// <p>“It’s 5–6 days…”</p>
```

## Footnotes

`[^label]` refers to a footnote, and `[^label]: text` defines it, as on GitHub. The definition can be anywhere in the document. Indent its later paragraphs by four spaces:

```scala
Markdown.toHtml("""Uni runs on three platforms[^1].

[^1]: The JVM, Scala.js, and Scala Native.
""")
```

The HTML shows the notes at the end, numbered in the order of their first reference, with links in both directions. It uses the ids `fn-<label>` and `fnref-<label>`, so two documents on one page need different labels. A note without a reference isn't shown, and a reference without a note stays plain text.

`Markdown.parse(text).footnotes` lists the notes with their numbers, for your own renderer.

## Work with the AST

`Markdown.parse` returns a `MarkdownDocument` of `Block` nodes with `Inline` content. You can inspect or transform it before rendering:

```scala
import wvlet.uni.text.markdown.{Block, Inline}

val doc = Markdown.parse("# Title\n\nSee [Uni](https://wvlet.org/uni).")

// Collect heading texts for a table of contents
val headings = doc.blocks.collect { case Block.Heading(level, inlines, _) =>
  (level, Inline.plainText(inlines))
}
// Seq((1, "Title"))

doc.toHtml() // render the document
```

| Block | Fields |
|-------|--------|
| `Heading` | `level`, `inlines` |
| `Paragraph` | `inlines` |
| `BlockQuote` | `blocks` |
| `ListBlock` | `ordered`, `start`, `tight`, `items` (`ListItem(blocks, checked, source)`) |
| `CodeBlock` | `info` (the language is its first word), `code`, `fenced` |
| `HtmlBlock` | `html` |
| `ThematicBreak` | |
| `Table` | `header`, `alignments`, `rows` |
| `FootnoteDefinition` | `label`, `blocks` |

Inline nodes are `Text`, `Code`, `Emphasis`, `Strong`, `Strikethrough`, `Link`, `Image`, `HtmlInline`, `SoftBreak`, `HardBreak`, and `FootnoteReference`.

Every node also has a last field, `source`, which records the text it was parsed from. See [Edit and write back](#edit-and-write-back). `source` has a default, so you can build nodes without it. It doesn't take part in equality, so two nodes with the same content are equal however they were written. A block's `span` gives the start and end offsets of its text in the input.

## Edit and write back

`doc.toMarkdown` writes a document back to Markdown. Without changes, the output is the input byte for byte, including blank lines, indentation, trailing spaces, `\r\n` line breaks, the frontmatter, and link reference definitions. Edit the AST with `copy`, and only the nodes you changed are rewritten:

```scala
val notes = Markdown.parse("# Notes\n\n- [ ] write _docs_\n- [x] add tests\n\nSee [uni][1].\n\n[1]: https://wvlet.org/uni\n")
val done = notes.copy(blocks = notes.blocks.map {
  case l: Block.ListBlock => l.copy(items = l.items.map(_.copy(checked = Some(true))))
  case b                  => b
})
done.toMarkdown
// # Notes
//
// - [x] write _docs_
// - [x] add tests
//
// See [uni][1].
//
// [1]: https://wvlet.org/uni
```

A changed node keeps the markers it was written with, such as `_` or `*` emphasis and `-` or `1)` list markers. Unchanged siblings keep their source text. New nodes use `*` emphasis, `-` bullets, fenced code, and inline links.

Changes to `frontmatter` are written back too. Only the changed parts of the header are rewritten, so its comments stay. See [Frontmatter](./yaml#frontmatter). `frontmatter = None` removes the header, and a document without one gets a new `---` header.

## Frontmatter

`Markdown.parse` reads a leading YAML header between `---` lines, as GitHub does for `.md` files. The header goes to `frontmatter` and isn't rendered. Block spans still count from the start of the whole text:

```scala
import wvlet.uni.weaver.Weaver

case class Post(title: String, tags: Seq[String] = Nil) derives Weaver

val page = Markdown.parse("---\ntitle: Hello\n---\nThe *body*\n")
val post = page.frontmatterAs[Post]   // Post(Hello, List())
val html = page.toHtml()              // <p>The <em>body</em></p>
```

If the header isn't a YAML mapping, as in `---\nSome text\n---`, or the YAML is invalid, the lines stay Markdown. Parsing never fails. `MarkdownConfig().withFrontmatter(false)` turns the header off and gives strict CommonMark, where a leading `---` is a thematic break. To read only the header, use [`Frontmatter`](./yaml#frontmatter).

## Not supported

The GFM tag filter, which escapes only some raw HTML tags. Raw HTML is either all escaped (the default) or all trusted.
