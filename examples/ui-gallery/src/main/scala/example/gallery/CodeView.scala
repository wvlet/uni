package example.gallery

import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Cancelable, Rx}
import wvlet.uni.text.syntax.{Language, Token, TokenKind}
import wvlet.uni.ui.{IconButton, Tooltip}

import scala.language.implicitConversions
import scala.scalajs.js

/**
  * The code panel: the story's `// #region` block with line numbers, a link to the lines on GitHub,
  * and a copy button. Each line is a `span.code-line` with `data-line` set to its line number in
  * the source file. It marks the lines `link` points at, and hovering a line points `link` at it,
  * so the preview outlines what that line creates. When a playground changes a prop, the lines that
  * changed flash.
  */
class CodeView(story: Rx[Story], link: Link) extends RxElement:
  private var root: Option[dom.Element] = None
  private var subscription              = Cancelable.empty
  // The code shown last, to flash the lines a playground change rewrote
  private var previous: (String, Seq[String]) = ("", Seq.empty)

  override def onMount(node: Any): Unit =
    root = Some(node.asInstanceOf[dom.Element])
    // Bring the line into view when the preview points at it
    subscription = link
      .lit
      .run { l =>
        if l.from == LinkSource.Preview then
          l.lines
            .headOption
            .foreach { n =>
              root
                .flatMap(r => Option(r.querySelector(s".code-line[data-line='${n}']")))
                .foreach(
                  _.asInstanceOf[js.Dynamic]
                    .scrollIntoView(js.Dynamic.literal(block = "nearest", behavior = "smooth"))
                )
            }
      }

  override def beforeUnmount: Unit = subscription.cancel

  private def line(nodes: Seq[DomNode], number: Int, changed: Boolean): RxElement = span(
    cls ->
      link
        .lit
        .map { l =>
          val lit =
            if l.lines.contains(number) then
              " is-lit"
            else
              ""
          val chg =
            if changed then
              " is-changed"
            else
              ""
          s"code-line${lit}${chg}"
        },
    data("line") -> number.toString,
    onmouseenter -> { () =>
      link.pointAtLine(number, LinkSource.Code)
    },
    onmouseleave -> { () =>
      link.clear(LinkSource.Code)
    },
    span(cls -> "code-ln", number.toString),
    span(cls -> "code-text", nodes)
  )

  private def lines(s: Story, src: StorySource, code: String): Seq[RxElement] =
    val now = code.split("\n", -1).toSeq
    // Flash only the lines a prop change rewrote in the same story, not a story switch
    val before =
      if previous._1 == s.id then
        previous._2
      else
        now
    previous = (s.id, now)
    val colored = CodeHighlight.lines(code, Language.scala)
    now
      .zipWithIndex
      .map((text, i) => line(colored(i), src.startLine + i, before.lift(i).exists(_ != text)))

  override def render: RxElement = div(
    cls -> "code-view",
    story.map { s =>
      s.source match
        case None =>
          div(cls -> "code-missing", s"No // #region ${s.id} block was found for this story.")
        case Some(src) =>
          div(
            cls -> "code-body",
            div(
              cls -> "code-toolbar",
              span(cls -> "code-file", Icons.file, src.file.split('/').last),
              span(cls -> "code-lines", s"L${src.startLine}–${src.endLine}"),
              div(cls  -> "code-toolbar__spacer"),
              CopyButton(s.code),
              Tooltip(
                "Open these lines on GitHub",
                trigger = a(
                  cls       -> "code-github",
                  href      -> src.githubUrl,
                  target    -> "_blank",
                  rel       -> "noopener",
                  ariaLabel -> "Open these lines on GitHub",
                  Icons.github
                )
              )
            ),
            pre(cls -> "code-block", code(s.code.map(c => lines(s, src, c))))
          )
    }
  )

end CodeView

/** Copies the current `code` to the clipboard, and shows a check mark for a moment after. */
class CopyButton(code: Rx[String]) extends RxElement:
  private val copied = Rx.variable(false)

  private def copy(): Unit =
    code.run(c => dom.window.navigator.clipboard.writeText(c)).cancel
    copied := true
    dom.window.setTimeout(() => copied := false, 1500)

  override def render: RxElement = Tooltip(
    "Copy the code",
    trigger = IconButton(
      "Copy the code",
      copied.map(c =>
        if c then
          Icons.check
        else
          Icons.copy
      )
    ).onClick(() => copy())
  )

end CopyButton

/**
  * A file to copy as it is, such as `build.sbt` or `index.html`: its name, a copy button, and the
  * text, colored by the language its extension names.
  */
class CodeBlock(file: String, text: String) extends RxElement:
  override def render: RxElement = div(
    cls -> "code-view code-snippet",
    div(
      cls -> "code-toolbar",
      span(cls -> "code-file", Icons.file, file),
      div(cls  -> "code-toolbar__spacer"),
      CopyButton(Rx.const(text))
    ),
    pre(
      cls -> "code-block",
      code(
        CodeHighlight
          .lines(text, CodeHighlight.languageOf(file))
          .map(nodes => span(cls -> "code-line", span(cls -> "code-text", nodes)))
      )
    )
  )

end CodeBlock

/**
  * Colors code with Uni's `SyntaxHighlighter` tokenizers: each token becomes a
  * `span.uni-code-<kind>`, the classes `CodeEditor` uses. The whole text is tokenized at once, so a
  * line inside a `"""` string or a block comment colors as part of it.
  */
object CodeHighlight:
  /** The language of a file, by its extension; plain text when no built-in language matches */
  def languageOf(file: String): Language =
    file.split('.').toSeq match
      case _ :+ ext if ext != file =>
        if ext == "sbt" then
          Language.scala
        else
          Language.builtIn.getOrElse(ext, Language.plainText)
      case _ =>
        Language.plainText

  /** The nodes of each line of `text`, split at `\n` */
  def lines(text: String, language: Language): IndexedSeq[Seq[DomNode]] =
    val lines = text.split("\n", -1)
    language.tokenizer.tokenizeAll(text).zipWithIndex.map((tokens, i) => line(lines(i), tokens))

  private def line(text: String, tokens: IndexedSeq[Token]): Seq[DomNode] =
    val out = Seq.newBuilder[DomNode]
    var pos = 0
    tokens.foreach { t =>
      if t.start > pos then
        out += text.substring(pos, t.start)
      val s = text.substring(t.start, t.end)
      if t.kind == TokenKind.Text then
        out += s
      else
        out += span(cls -> s"uni-code-${t.kind.cssName}", s)
      pos = t.end
    }
    if pos < text.length then
      out += text.substring(pos)
    out.result()

end CodeHighlight
