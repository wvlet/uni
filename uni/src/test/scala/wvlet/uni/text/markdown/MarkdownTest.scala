package wvlet.uni.text.markdown

import wvlet.uni.json.JSON
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

class MarkdownTest extends UniTest:

  test("render CommonMark to HTML") {
    Markdown.toHtml("# Title\n\nHello *world* and **bold** `code`.\n") shouldBe
      "<h1>Title</h1>\n<p>Hello <em>world</em> and <strong>bold</strong> <code>code</code>.</p>\n"
    Markdown.toHtml("- a\n- b\n\n1. x\n2. y\n") shouldBe
      "<ul>\n<li>a</li>\n<li>b</li>\n</ul>\n<ol>\n<li>x</li>\n<li>y</li>\n</ol>\n"
    Markdown.toHtml("```scala\nval x = 1 < 2\n```\n") shouldBe
      "<pre><code class=\"language-scala\">val x = 1 &lt; 2\n</code></pre>\n"
    Markdown.toHtml("> quote\n\n---\n[uni][1]\n\n[1]: https://wvlet.org/uni \"Uni\"\n") shouldBe
      "<blockquote>\n<p>quote</p>\n</blockquote>\n<hr />\n<p><a href=\"https://wvlet.org/uni\" title=\"Uni\">uni</a></p>\n"
  }

  test("decode entities and Unicode punctuation on every platform") {
    Markdown.toHtml("&copy; &#x1F600; &ngE; &bogus;") shouldBe "<p>© 😀 ≧̸ &amp;bogus;</p>\n"
    // A Unicode punctuation character before `*` lets the emphasis open
    Markdown.toHtml("«*a*»") shouldBe "<p>«<em>a</em>»</p>\n"
    Markdown.toHtml("[ẞ]\n\n[SS]: /url") shouldBe "<p><a href=\"/url\">ẞ</a></p>\n"
    Markdown.toHtml("[link](/ä b)") shouldBe "<p>[link](/ä b)</p>\n"
    Markdown.toHtml("[link](</ä b>)") shouldBe "<p><a href=\"/%C3%A4%20b\">link</a></p>\n"
  }

  test("render GitHub Flavored Markdown extensions") {
    Markdown.toHtml("| a | b |\n|:--|--:|\n| 1 | 2 |\n") shouldBe
      "<table>\n<thead>\n<tr>\n<th align=\"left\">a</th>\n<th align=\"right\">b</th>\n</tr>\n</thead>\n<tbody>\n<tr>\n<td align=\"left\">1</td>\n<td align=\"right\">2</td>\n</tr>\n</tbody>\n</table>\n"
    Markdown.toHtml("- [x] done\n- [ ] todo\n") shouldBe
      "<ul>\n<li><input checked=\"\" disabled=\"\" type=\"checkbox\"> done</li>\n<li><input disabled=\"\" type=\"checkbox\"> todo</li>\n</ul>\n"
    Markdown.toHtml("~~old~~ new") shouldBe "<p><del>old</del> new</p>\n"
    Markdown.toHtml("See www.example.com/a.") shouldBe
      "<p>See <a href=\"http://www.example.com/a\">www.example.com/a</a>.</p>\n"
    Markdown.toHtml("mail me@example.com") shouldBe
      "<p>mail <a href=\"mailto:me@example.com\">me@example.com</a></p>\n"
  }

  test("follow CommonMark only when GFM is disabled") {
    val strict = MarkdownConfig().withGfm(false)
    Markdown.toHtml("~~a~~ www.example.com", strict) shouldBe "<p>~~a~~ www.example.com</p>\n"
    Markdown.toHtml("| a |\n|---|\n", strict) shouldBe "<p>| a |\n|---|</p>\n"
  }

  test("escape raw HTML and drop unsafe links by default") {
    Markdown.toHtml("<script>alert(1)</script>\n\nhi <b>x</b>") shouldBe
      "&lt;script&gt;alert(1)&lt;/script&gt;\n<p>hi &lt;b&gt;x&lt;/b&gt;</p>\n"
    Markdown.toHtml(
      "[x](javascript:alert(1)) ![i](data:image/png;base64,AA) [d](data:text/html,x)"
    ) shouldBe
      "<p><a href=\"\">x</a> <img src=\"data:image/png;base64,AA\" alt=\"i\" /> <a href=\"\">d</a></p>\n"

    // Scheme checks do not depend on case or the default locale
    Markdown.toHtml("[x](JAVASCRIPT:alert(1)) [y](VBScript:x)") shouldBe
      "<p><a href=\"\">x</a> <a href=\"\">y</a></p>\n"

    val trusted = MarkdownConfig().withRawHtml(true)
    Markdown.toHtml("hi <b>x</b>", trusted) shouldBe "<p>hi <b>x</b></p>\n"
    Markdown.toHtml("[x](javascript:go)", trusted) shouldBe
      "<p><a href=\"javascript:go\">x</a></p>\n"
  }

  test("build an AST with block spans") {
    val text = "# Title\n\nSome *text*\n\n- [x] item\n"
    val doc  = Markdown.parse(text)
    doc.blocks shouldMatch {
      case Seq(
            Block.Heading(1, Seq(Inline.Text("Title", _)), _),
            Block.Paragraph(
              Seq(Inline.Text("Some ", _), Inline.Emphasis(Seq(Inline.Text("text", _)), _)),
              _
            ),
            Block.ListBlock(
              false,
              _,
              true,
              Seq(ListItem(Seq(Block.Paragraph(Seq(Inline.Text("item", _)), _)), Some(true), _)),
              _
            )
          ) =>
    }
    val spans = doc.blocks.map(b => text.substring(b.span.start, b.span.end))
    spans shouldBe Seq("# Title", "Some *text*", "- [x] item")
  }

  test("handle pathological inputs in linear-ish time") {
    val inputs = Seq(
      "*a " * 5000,
      "[" * 5000 + "a" + "]" * 5000,
      "_" * 10000,
      "> " * 1000 + "a",
      "- " * 1000 + "a",
      "<" * 5000,
      "`" * 5000 + "a",
      "**a*" * 3000,
      // Deep inline nesting, unterminated HTML, and long autolink candidates
      "**" * 3000 + "a" + "**" * 3000,
      "a " + "<!--" * 5000,
      "[^" * 5000 + "]" * 5000 + "\n\n[^a]: x",
      "[^a]" * 5000 + "\n\n[^a]: x",
      "x[^a]\n\n" + "[^a]: " * 2000,
      // Unclosed emphasis before many brackets
      "*a [^1] " * 40000 + "\n\n[^1]: x",
      "*a [x](y) " * 40000,
      "(www." * 5000,
      "www.a.com" + ")" * 5000,
      "x\n" +
        Seq
          .tabulate(5000)(i =>
            if i % 2 == 0 then
              "-:|-:"
            else
              "-:"
          )
          .mkString("\n")
    )
    inputs.foreach { s =>
      Markdown.toHtml(s).nonEmpty shouldBe true
    }
    // Reference definitions alone render nothing
    Markdown.toHtml((0 until 3000).map(i => s"[r${i}]: /u").mkString("\n")) shouldBe ""
  }

  test("read frontmatter in the same pass") {
    case class Post(title: String, tags: Seq[String] = Nil) derives Weaver

    val text = "---\ntitle: Hello\ntags: [a]\n---\n# Body\n"
    val doc  = Markdown.parse(text)
    doc.frontmatterAs[Post] shouldBe Post("Hello", Seq("a"))
    doc.toHtml() shouldBe "<h1>Body</h1>\n"
    // Spans point into the original text, header included
    doc.blocks.head.span.start shouldBe text.indexOf("# Body")

    // \r\n line breaks, an empty header, and a header with no body
    Markdown.parse("---\r\ntitle: A\r\n---\r\ntext").frontmatterAs[Post] shouldBe Post("A")
    val empty = Markdown.parse("---\n---\ntext")
    empty.frontmatter.isDefined shouldBe true
    empty.toHtml() shouldBe "<p>text</p>\n"
    Markdown.parse("---\ntitle: A\n---").blocks shouldBe Nil
  }

  test("keep Markdown when the header is not a YAML mapping or frontmatter is off") {
    // A plain line between rules is a setext heading, not a scalar header
    Markdown.toHtml("---\nSome text\n---\n") shouldBe "<hr />\n<h2>Some text</h2>\n"
    Markdown.parse("---\nSome text\n---\n").frontmatter shouldBe None
    // Invalid YAML falls back to Markdown instead of failing
    Markdown.parse("---\na: [\n---\n").frontmatter shouldBe None

    val strict = MarkdownConfig().withFrontmatter(false)
    Markdown.toHtml("---\ntitle: A\n---\n", strict) shouldBe "<hr />\n<h2>title: A</h2>\n"
  }

  test("write an unchanged document back byte for byte") {
    val text = "---\ntitle: A\n---\n\n#  Title  \r\n\n\n* one\n*   two\n\n> _quote_\n\n    code\n"
    Markdown.parse(text).toMarkdown shouldBe text
  }

  test("change one paragraph and keep the rest as written") {
    val text =
      "# Title\n\nKeep  _this_   as is.\n\nChange *this* [link][r] word.\n\n[r]: https://wvlet.org\n"
    val doc    = Markdown.parse(text)
    val edited = doc.copy(blocks =
      doc
        .blocks
        .map {
          case p @ Block.Paragraph(in @ Seq(Inline.Text("Change ", _), _*), _) =>
            p.copy(inlines = Inline.Text("Changed ") +: in.tail)
          case b =>
            b
        }
    )
    edited.toMarkdown shouldBe
      "# Title\n\nKeep  _this_   as is.\n\nChanged *this* [link][r] word.\n\n[r]: https://wvlet.org\n"
  }

  test("toggle tasks and add list items") {
    def editList(text: String)(f: Block.ListBlock => Block.ListBlock): String =
      val doc = Markdown.parse(text)
      doc
        .copy(blocks =
          doc
            .blocks
            .map {
              case l: Block.ListBlock =>
                f(l)
              case b =>
                b
            }
        )
        .toMarkdown

    editList("- [ ] write docs\n- [x] add tests\n") { l =>
      l.copy(items = l.items.map(_.copy(checked = Some(true))))
    } shouldBe "- [x] write docs\n- [x] add tests\n"

    // The example in docs/text/markdown.md
    val notes =
      "# Notes\n\n- [ ] write _docs_\n- [x] add tests\n\nSee [uni][1].\n\n[1]: https://wvlet.org/uni\n"
    editList(notes) { l =>
      l.copy(items = l.items.map(_.copy(checked = Some(true))))
    } shouldBe notes.replace("[ ]", "[x]")

    editList("1) one\n2) two\n") { l =>
      l.copy(items = l.items :+ ListItem(Seq(Block.Paragraph(Seq(Inline.Text("three")))), None))
    } shouldBe "1) one\n2) two\n3) three\n"
  }

  test("insert and remove blocks inside containers") {
    val quote = Markdown.parse("> a\n")
    quote
      .copy(blocks =
        quote
          .blocks
          .map {
            case q: Block.BlockQuote =>
              q.copy(blocks = q.blocks :+ Block.Paragraph(Seq(Inline.Text("b"))))
            case b =>
              b
          }
      )
      .toMarkdown shouldBe "> a\n>\n> b\n"

    val doc = Markdown.parse("a\n\nb\n\nc\n")
    doc.copy(blocks = doc.blocks.patch(1, Nil, 1)).toMarkdown shouldBe "a\n\nc\n"
  }

  test("keep CRLF line breaks and the frontmatter when editing") {
    val doc = Markdown.parse("---\r\ntitle: A\r\n---\r\n\r\n# A\r\n\r\nold\r\n")
    doc
      .copy(blocks = doc.blocks.updated(1, Block.Paragraph(Seq(Inline.Text("new")))))
      .toMarkdown shouldBe "---\r\ntitle: A\r\n---\r\n\r\n# A\r\n\r\nnew\r\n"
  }

  test("write frontmatter changes back, keeping the header's comments") {
    val doc = Markdown.parse("---\r\ntitle: Hello  # t\r\n---\r\n\r\n# Head\r\n")
    doc.copy(frontmatter = Some(JSON.parse("""{"title":"Bye"}"""))).toMarkdown shouldBe
      "---\r\ntitle: Bye  # t\r\n---\r\n\r\n# Head\r\n"
    doc.copy(frontmatter = None).toMarkdown shouldBe "# Head\r\n"
    Markdown
      .parse("# Head\n")
      .copy(frontmatter = Some(JSON.parse("""{"title":"New"}""")))
      .toMarkdown shouldBe "---\ntitle: New\n---\n# Head\n"
  }

  test("write a document built in code") {
    MarkdownDocument(
      Seq(
        Block.Heading(1, Seq(Inline.Text("Hi"))),
        Block.Paragraph(Seq(Inline.Text("a "), Inline.Strong(Seq(Inline.Text("b*"))))),
        Block.CodeBlock("scala", "val x = 1\n", fenced = true)
      )
    ).toMarkdown shouldBe "# Hi\n\na **b\\***\n\n```scala\nval x = 1\n```\n"
  }

  test("rewrite edited nodes without losing their meaning") {
    def edit(text: String)(f: PartialFunction[Block, Block]): String =
      val doc = Markdown.parse(text)
      doc.copy(blocks = doc.blocks.map(b => f.applyOrElse(b, identity))).toMarkdown

    // A setext heading keeps its underline only for its own level
    edit("Title\n=====\n") { case h: Block.Heading =>
      h.copy(level = 2)
    } shouldBe "Title\n-----\n"
    edit("Title\n=====\n") { case h: Block.Heading =>
      h.copy(level = 3)
    } shouldBe "### Title\n"

    // An item that is no longer a task drops its marker
    edit("- [ ] todo\n") { case l: Block.ListBlock =>
      l.copy(items = l.items.map(_.copy(checked = None)))
    } shouldBe "- todo\n"

    // Text from an entity before a line break stays intact
    edit("a&#32;\nb\n") { case p @ Block.Paragraph(in, _) =>
      p.copy(inlines = Inline.Text("x") +: in.tail)
    } shouldBe "x\nb\n"

    // Removing a block keeps the link reference definitions before it
    val doc = Markdown.parse("a\n\n[r]: /u\n\nb\n\nc [r]\n")
    val out = doc.copy(blocks = doc.blocks.patch(1, Nil, 1)).toMarkdown
    out shouldBe "a\n\n[r]: /u\n\nc [r]\n"
    Markdown.toHtml(out) shouldBe "<p>a</p>\n<p>c <a href=\"/u\">r</a></p>\n"
  }

  test("limit the nesting of block quotes and lists") {
    def quoteDepth(blocks: Seq[Block]): Int = blocks
      .collect { case Block.BlockQuote(children, _) =>
        1 + quoteDepth(children)
      }
      .maxOption
      .getOrElse(0)
    quoteDepth(Markdown.parse("> " * 150 + "a").blocks) shouldBe 100
  }

  test("render footnotes in the order of their first reference") {
    val md =
      """B[^b] and A[^A], B again[^b].
      |
      |[^a]: Note *a*.
      |[^b]: Note b.
      |
      |    ```
      |    code
      |    ```
      |[^unused]: Nothing
      |
      |After, and [^missing].
      |""".stripMargin
    Markdown.toHtml(md) shouldBe
      """<p>B<sup class="footnote-ref"><a href="#fn-b" id="fnref-b" data-footnote-ref>1</a></sup> and A<sup class="footnote-ref"><a href="#fn-a" id="fnref-a" data-footnote-ref>2</a></sup>, B again<sup class="footnote-ref"><a href="#fn-b" id="fnref-b-2" data-footnote-ref>1</a></sup>.</p>
        |<p>After, and [^missing].</p>
        |<section class="footnotes" data-footnotes>
        |<ol>
        |<li id="fn-b">
        |<p>Note b.</p>
        |<pre><code>code
        |</code></pre>
        |<a href="#fnref-b" class="footnote-backref" data-footnote-backref data-footnote-backref-idx="1" aria-label="Back to reference 1">↩</a> <a href="#fnref-b-2" class="footnote-backref" data-footnote-backref data-footnote-backref-idx="1-2" aria-label="Back to reference 1-2">↩<sup class="footnote-ref">2</sup></a>
        |</li>
        |<li id="fn-a">
        |<p>Note <em>a</em>. <a href="#fnref-a" class="footnote-backref" data-footnote-backref data-footnote-backref-idx="2" aria-label="Back to reference 2">↩</a></p>
        |</li>
        |</ol>
        |</section>
        |""".stripMargin
    val doc = Markdown.parse(md)
    doc.footnotes.map(f => (f.number, f.definition.label, f.references)) shouldBe
      Seq((1, "b", 2), (2, "a", 1))
    doc.footnotes.last.matches("A") shouldBe true
    // A link or an image still wins, and labels have no spaces
    Markdown
      .toHtml("[^1](/u) ![^1]\n\n[^1]: x")
      .startsWith("<p><a href=\"/u\">^1</a> !<sup") shouldBe true
    Markdown.toHtml("[^a b] [^]\n\n[^a b]: x\n[^]: y").contains("footnotes") shouldBe false
    Markdown.toHtml("a[^1]\n\n[^1]: x", MarkdownConfig().withGfm(false)) shouldBe
      "<p>a<a href=\"x\">^1</a></p>\n"
    // Labels are escaped in ids
    Markdown.toHtml("a[^\"<b>]\n\n[^\"<b>]: x").contains("<b>") shouldBe false
    // Footnotes that refer to each other, or to themselves
    Markdown.parse("a[^1]\n\n[^1]: x[^2]\n[^2]: y[^1][^2]").footnotes.map(_.references) shouldBe
      Seq(2, 2)
  }

  test("write footnotes back, unchanged and edited") {
    val md =
      "> See[^1] and[^1]\\: x\n>\n> [^1]:  Old *text*\n>     more\n>\n>     - item\n\nEnd[^2]\n\n[^2]:\n    late\n"
    val doc = Markdown.parse(md)
    doc.toMarkdown shouldBe md
    Markdown.parse(md.replace("\n", "\r\n")).toMarkdown shouldBe md.replace("\n", "\r\n")

    val edited = doc.copy(blocks =
      doc
        .blocks
        .map {
          case q: Block.BlockQuote =>
            q.copy(blocks =
              q.blocks
                .map {
                  case d: Block.FootnoteDefinition =>
                    d.copy(blocks =
                      Block.Paragraph(
                        Seq(Inline.Text("New"), Inline.SoftBreak(), Inline.Text("text"))
                      ) +: d.blocks.tail
                    )
                  case b =>
                    b
                }
            )
          case b =>
            b
        }
    )
    edited.toMarkdown shouldBe md.replace("Old *text*\n>     more", "New\n>     text")

    // Built in code; `[^1]:` at the start of a paragraph must not define a footnote
    val built = MarkdownDocument(
      Seq(
        Block.Paragraph(Seq(Inline.FootnoteReference("1"), Inline.Text(": see [^1]"))),
        Block.FootnoteDefinition(
          "1",
          Seq(Block.Paragraph(Seq(Inline.Text("a"))), Block.CodeBlock("", "x\ny\n", fenced = true))
        )
      )
    )
    built.toMarkdown shouldBe "[^1]\\: see \\[^1\\]\n\n[^1]: a\n\n    ```\n    x\n    y\n    ```\n"
    Markdown.parse(built.toMarkdown) shouldBe built
  }

  test("keep edited footnotes and their neighbors readable") {
    def edit(md: String, config: MarkdownConfig = MarkdownConfig())(
        f: PartialFunction[Block, Block]
    ): String =
      val doc    = Markdown.parse(md, config)
      val edited = doc.copy(blocks = doc.blocks.map(b => f.applyOrElse(b, identity)))
      val out    = edited.toMarkdown
      Markdown.parse(out, config) shouldBe edited
      out

    // A table after a first line in the note
    edit("[^n]: x\n    a | b\n    - | -\n    1 | 2\n") { case d: Block.FootnoteDefinition =>
      d.copy(blocks =
        d.blocks
          .map {
            case t: Block.Table =>
              t.copy(rows = Nil)
            case b =>
              b
          }
      )
    } shouldBe "[^n]: x\n    | a | b |\n    | --- | --- |\n"
    // Indented code can't start on the marker's line
    edit("[^1]:\n        code\n") { case d: Block.FootnoteDefinition =>
      d.copy(label = "2")
    } shouldBe "[^2]:\n        code\n"
    val code = MarkdownDocument(
      Seq(Block.FootnoteDefinition("1", Seq(Block.CodeBlock("", "x\n", fenced = false))))
    )
    Markdown.parse(code.toMarkdown) shouldBe code

    // A colon after a reference, by what is written
    def text(p: Block.Paragraph, t: String): Block.Paragraph = p.copy(inlines =
      p.inlines
        .map {
          case x: Inline.Text =>
            x.copy(text = t)
          case x =>
            x
        }
    )
    edit("[^1]\\*foo\n\n[^1]: x") { case p: Block.Paragraph =>
      text(p, ":new")
    } shouldBe "[^1]\\:new\n\n[^1]: x"
    edit("[^1]&#58; x *b*\n\n[^1]: x") { case p: Block.Paragraph =>
      p.copy(inlines = p.inlines :+ Inline.Text(" c"))
    } shouldBe "[^1]&#58; x *b* c\n\n[^1]: x"
    edit("a[^1]: x *b*\n\n[^1]: x") { case p: Block.Paragraph =>
      p.copy(inlines = p.inlines :+ Inline.Text(" c"))
    } shouldBe "a[^1]: x *b* c\n\n[^1]: x"

    // A quote whose partner is gone
    edit("'a *b*' c", MarkdownConfig().withSmartPunctuation(true)) { case p: Block.Paragraph =>
      p.copy(inlines = Seq(p.inlines.head, Inline.Code("d")))
    } shouldBe "\u2018a `d`"
  }

  test("give each footnote reference its own id") {
    def ids(md: String): Seq[String] =
      "id=\"([^\"]*)\"".r.findAllMatchIn(Markdown.toHtml(md)).map(_.group(1)).toSeq
    val clash = ids("x[^a] y[^a] z[^a-2]\n\n[^a]: 1\n[^a-2]: 2")
    clash.distinct shouldBe clash
    clash.size shouldBe 5
    val encoded = ids("x[^é] y[^%C3%A9]\n\n[^é]: 1\n[^%C3%A9]: 2")
    encoded.distinct shouldBe encoded
  }

  test("read smart punctuation only when it is on") {
    val smart                   = MarkdownConfig().withSmartPunctuation(true)
    def text(s: String): String = Markdown.toHtml(s, smart).stripPrefix("<p>").stripSuffix("</p>\n")
    Markdown.toHtml("\"a\" -- 'b'...") shouldBe "<p>&quot;a&quot; -- 'b'...</p>\n"
    text("\"Hello,\" said the spider. \"'Shelob' is my name.\"") shouldBe
      "“Hello,” said the spider. “‘Shelob’ is my name.”"
    text("'He said, \"I want to go.\"' Were you alive in the 70's? '90s, 'don't go'") shouldBe
      "‘He said, “I want to go.”’ Were you alive in the 70’s? ’90s, ‘don’t go’"
    // Next to code, emphasis, and links
    text("\"`a`\" \"*b*\" *\"c\"* \"[d](/u)\"") shouldBe
      "“<code>a</code>” “<em>b</em>” <em>“c”</em> “<a href=\"/u\">d</a>”"
    text("\"stop.\"[^1] 'this.'[^1] \"stop.\"![i](u)") shouldBe
      "“stop.”[^1] ‘this.’[^1] “stop.”<img src=\"u\" alt=\"i\" />"
    Markdown.toHtml("\"stop.\"[^1]\n\n[^1]: x", smart).startsWith("<p>“stop.”<sup") shouldBe true
    text("a--b a---b -- ---- ----- ------- x-y") shouldBe "a–b a—b – –– —– —–– x-y"
    text("Ellipses...and...and.... ..") shouldBe "Ellipses…and…and…. .."
    // Escapes, entities, code, and URLs keep their text
    text("\\\"a\\\" 6\\-\\-7 \\.\\.. &quot;b&quot;") shouldBe "&quot;a&quot; 6--7 ... &quot;b&quot;"
    text("`a--b` https://x.com/a--b <https://x.com/a--b> \"c\"") shouldBe
      "<code>a--b</code> <a href=\"https://x.com/a--b\">https://x.com/a--b</a> <a href=\"https://x.com/a--b\">https://x.com/a--b</a> “c”"
    // Writing back keeps the straight characters
    val doc = Markdown.parse("\"a\" -- *b*\n\nc -- d\n", smart)
    doc.toMarkdown shouldBe "\"a\" -- *b*\n\nc -- d\n"
    val Seq(p: Block.Paragraph, q) = doc.blocks: @unchecked
    doc
      .copy(blocks =
        Seq(p.copy(inlines = p.inlines.init :+ Inline.Strong(Seq(Inline.Text("-- \"x\"")))), q)
      )
      .toMarkdown shouldBe "\"a\" -- **\\-\\- \\\"x\\\"**\n\nc -- d\n"
  }

end MarkdownTest
