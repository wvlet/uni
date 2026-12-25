package example.gallery

import example.gallery.stories.StartStories
import org.scalajs.dom
import wvlet.uni.dom.all.{cls, div, styleAttr, RxElement}
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.log.{BufferedLogHandler, LogFormatter, Logger}
import wvlet.uni.rx.{Rx, RxEvent, RxRunner, RxTracker}
import wvlet.uni.text.syntax.Language
import wvlet.uni.ui.ColorScheme

import scala.concurrent.{ExecutionContext, Promise}
import scala.language.implicitConversions

/** The pages, their examples and code, and the gallery shell, rendered into a real DOM. */
class GalleryTest extends DomTestSupport:

  private def story(id: String): Story        = Pages.story(id).get
  private def page(id: String): ComponentPage = Pages.find(id).get

  private def waitMs(ms: Int): Rx[Unit] =
    val p = Promise[Unit]()
    dom.window.setTimeout(() => p.success(()), ms)
    Rx.future(p.future)(using ExecutionContext.parasitic)

  // Frame callbacks run in the order they were requested, so those already waiting run first
  private def waitFrame(): Rx[Unit] =
    val p = Promise[Unit]()
    dom.window.requestAnimationFrame(_ => p.success(()))
    Rx.future(p.future)(using ExecutionContext.parasitic)

  test("every example has a // #region block for its code panel") {
    Pages.stories.filter(_.source.isEmpty).map(_.id) shouldBe Seq.empty
  }

  test("example ids are unique and start with their page's id") {
    Pages.stories.map(_.id).distinct.size shouldBe Pages.stories.size
    Pages.all.foreach(p => p.examples.foreach(s => s.id.startsWith(s"${p.id}/") shouldBe true))
    Pages.all.map(_.id).distinct.size shouldBe Pages.all.size
  }

  test("every component page lists its component's API, starting with how to create it") {
    Pages.all.foreach(p => p.examples.nonEmpty shouldBe true)
    Pages
      .all
      .filter(_.isComponent)
      .foreach { p =>
        p.api.nonEmpty shouldBe true
        p.api.head.kind shouldBe "create"
      }
    Pages
      .all
      .filterNot(_.isComponent)
      .map(_.id)
      .forall(id => id.startsWith("rx-") || id == "theming") shouldBe true
    val button = page("button").api
    button.map(_.signature) shouldContain ".withLabel(l: String)"
    button.find(_.signature == ".withLabel(l: String)").get.doc shouldContain "accessible name"
    page("toast").api.map(_.signature) shouldContain ".info(message: String, durationMs: Int)"
  }

  test("a hash names a page or one of its examples; old story ids still work") {
    Pages.route("#/button").map(r => (r.page.id, r.example.map(_.id))) shouldBe
      Some(("button", None))
    Pages.route("#/button/disabled").flatMap(_.example).map(_.id) shouldBe Some("button/disabled")
    Pages.route("#/controls/buttons").flatMap(_.example).map(_.id) shouldBe Some("button/variants")
    Pages.route("#/no/such").isEmpty shouldBe true
    Pages.route("").isEmpty shouldBe true
  }

  test("a URL without a hash opens Get started, which #/start also names") {
    Pages.first.page.id shouldBe "start"
    Pages.route("#/start").map(_.page) shouldBe Some(StartStories.page)
    Pages.groups.head.pages.map(_.name) shouldBe Seq("Get started")
    Pages.all.exists(_.id == "start") shouldBe false
  }

  test("Get started shows the build files, the imports, and the first app next to its code") {
    val m = mount(
      Gallery(
        Rx.variable(Pages.first),
        Rx.variable(ColorScheme.Light),
        Rx.variable(ViewMode.Split),
        embed = false
      )
    )
    settle().map { _ =>
      m.get(".story-title").textContent shouldBe "Get started"
      m.queryAll(".start-step").map(_.id) shouldBe StartView.steps.map(_._1)
      val files = m.queryAll(".code-snippet .code-file").map(_.textContent)
      files shouldContain "project/plugins.sbt"
      files shouldContain "build.sbt"
      files shouldContain "web/index.html"
      val build = m.queryAll(".code-snippet").find(_.textContent.contains("uniUiCssFile")).get
      build.textContent shouldContain s"\"uni\" % \"${BuildInfo.uniVersion}\""
      // Each file has its own copy button
      m.queryAll(".code-snippet [aria-label='Copy the code']").size shouldBe
        m.queryAll(".code-snippet").size
      // The first app runs in the example card, next to its code
      m.querySelector(".story-stage input").isDefined shouldBe true
      m.get(".story-card .code-block").textContent shouldContain "Hello().renderTo(\"app\")"
      m.get(".gallery-sidebar [aria-selected=true]").textContent shouldContain "Get started"
    }
  }

  test("a region keeps its file and lines, so the GitHub link points at the code") {
    val src = story("button/variants").source.get
    src.file shouldBe
      "examples/ui-gallery/src/main/scala/example/gallery/stories/ControlStories.scala"
    src.code.startsWith("def buttonVariants: RxElement =") shouldBe true
    src.code.contains("#region") shouldBe false
    src.githubUrl shouldContain s"#L${src.startLine}-L${src.endLine}"
  }

  test("shown code drops the inline modifier, so copied code is a plain method") {
    val stillInline = StorySources
      .all
      .collect {
        case (id, src) if src.code.linesIterator.exists(_.trim.startsWith("inline def")) =>
          id
      }
    stillInline.toSeq shouldBe Seq.empty
  }

  test("every example mounts and unmounts cleanly") {
    // Cancelable.merge logs each cleanup that throws, as a warning on this logger
    val logger   = Logger("wvlet.uni.rx.Cancelable")
    val warnings = BufferedLogHandler(LogFormatter.BareFormatter)
    logger.addHandler(warnings)
    try
      Pages
        .stories
        .foreach { s =>
          val m = mount(s.render())
          (m.container.childElementCount > 0) shouldBe true
          m.unmount()
          // DomTestSupport unmounts it again after the test
          m.unmount()
        }
      warnings.logs shouldBe Seq.empty
    finally
      logger.clearHandlers
  }

  test("the gallery shows a page with a card per example") {
    val current = Rx.variable(Pages.route("#/tabs").get)
    val m       = mount(
      Gallery(current, Rx.variable(ColorScheme.Light), Rx.variable(ViewMode.Split), embed = false)
    )
    settle().map { _ =>
      m.get(".story-title").textContent shouldBe "Tabs"
      m.queryAll(".example-section").size shouldBe page("tabs").examples.size
      m.queryAll(".example-title").map(_.textContent) shouldBe page("tabs").examples.map(_.title)
      current := Pages.route("#/select").get
      m.get(".story-title").textContent shouldBe "Select"
      m.get(".code-block").textContent shouldContain "Select(size"
    }
  }

  test("embed mode shows one example's card, without the shell") {
    val m = mount(
      Gallery(
        Rx.variable(Pages.route("#/button/busy").get),
        Rx.variable(ColorScheme.Light),
        Rx.variable(ViewMode.Split),
        embed = true
      )
    )
    m.querySelector(".gallery-rail") shouldBe None
    m.querySelector("[role=tree]") shouldBe None
    m.queryAll(".story-card").size shouldBe 1
    m.get(".story-toolbar__title").textContent shouldBe "Busy"
  }

  test("the view switch shows the preview, the code, both, or the agent view") {
    val mode = Rx.variable(ViewMode.Preview)
    val m    = mount(StoryView(Rx.variable(story("button/variants")), mode, embed = true))
    m.get(".story-body").getAttribute("data-view") shouldBe "preview"
    m.querySelector(".story-code-full") shouldBe None
    m.get(".uni-pane").getAttribute("data-state") shouldBe "closed"
    mode := ViewMode.Code
    m.querySelector(".story-code-full").isDefined shouldBe true
    mode := ViewMode.Split
    m.get(".uni-pane").getAttribute("data-state") shouldBe "open"
    m.querySelector(".story-side .code-view").isDefined shouldBe true
    mode := ViewMode.Agent
    m.querySelector(".story-side .agent-view").isDefined shouldBe true
  }

  test("on a narrow card the code goes below the preview instead of covering it") {
    val m = mount(
      div(
        styleAttr -> "width: 600px; height: 600px; display: flex; flex-direction: column",
        StoryView(Rx.variable(story("button/variants")), Rx.variable(ViewMode.Split), embed = true)
      )
    )
    settle()
      .flatMap(_ => settle())
      .map { _ =>
        m.get(".story-body").getAttribute("data-layout") shouldBe "stacked"
        m.querySelector(".story-side--stacked .code-view").isDefined shouldBe true
      }
  }

  // Cards as tall as the docs embeds. The story adds 56px and 44px of padding around its card, which
  // an embed page does not have.
  for
    (mode, layout, width, box) <- Seq(
      (ViewMode.Code, "row", 1000, ".story-code-full"),
      (ViewMode.Code, "stacked", 600, ".story-code-full"),
      (ViewMode.Split, "row", 1000, ".uni-pane .story-side"),
      (ViewMode.Split, "stacked", 600, ".story-side--stacked")
    )
    height <- Seq(360, 300)
  do
    test(s"the code scrolls to its last line: ${mode}, ${layout}, ${height}px") {
      withCss(UiCssTokens.text + GalleryCss.text) {
        val m = mount(
          div(
            styleAttr ->
              s"width: ${width + 56}px; height: ${height +
                  44}px; display: flex; flex-direction: column",
            StoryView(Rx.variable(story("data-table/results")), Rx.variable(mode), embed = true)
          )
        )
        // The pane slides open in Split, so wait past its transition
        settle()
          .flatMap(_ => waitMs(400))
          .map { _ =>
            m.get(".story-body").getAttribute("data-layout") shouldBe layout
            // The closed side pane keeps a code block of its own
            val block = m.get(s"${box} > .code-view .code-block")
            (block.scrollHeight > block.clientHeight) shouldBe true
            block.scrollTop = block.scrollHeight
            val last = block.querySelector(".code-line:last-child").getBoundingClientRect()
            val view = block.getBoundingClientRect()
            val card = m.get(".story-card").getBoundingClientRect()
            val body = m.get(".story-body").getBoundingClientRect()
            card.height shouldBe height.toDouble
            (last.top >= view.top) shouldBe true
            // The event log is between the body and the bottom of the card
            (last.bottom <= body.bottom) shouldBe true
          }
      }
    }

  end for

  test("the macro lists each component with the line that creates it") {
    val s     = story("button/variants")
    val src   = s.source.get
    val lines = src.code.split("\n").toSeq
    s.kinds shouldBe Seq("Button")
    s.tags.size shouldBe 6
    s.tags.foreach(t => lines(t.line - src.startLine) shouldContain "Button(")
    story("dialog/basic").kinds shouldBe Seq("Button", "Dialog", "Input")
    // MenuItem entries are MenuEntry, not RxElement, so the macro leaves them as they are
    story("menu/basic").kinds.toSet shouldBe Set("Menu", "Button")
  }

  test("a component that the story keeps in a val is listed with the line that creates it") {
    val s     = story("code-editor/folding")
    val src   = s.source.get
    val lines = src.code.split("\n").toSeq
    s.kinds shouldBe Seq("CodeEditor", "Button")
    val editor = s.tags.filter(_.kind == "CodeEditor")
    editor.map(t => lines(t.line - src.startLine).trim) shouldBe
      Seq("val editor = CodeEditor(source)")
    val m = mount(s.render())
    settle().map { _ =>
      val tagged = m.queryAll("[data-src-kind=CodeEditor]")
      tagged.map(_.getAttribute("data-src-line")) shouldBe editor.map(_.line.toString)
      // The buttons work on the editor that is shown
      m.queryAll("[data-src-kind=Button]").head.asInstanceOf[dom.html.Button].click()
      m.get("textarea").asInstanceOf[dom.html.TextArea].value shouldNotContain "retries: 3"
      m.queryAll("[data-src-kind=Button]")(1).asInstanceOf[dom.html.Button].click()
      m.get("textarea").asInstanceOf[dom.html.TextArea].value shouldContain "retries: 3"
    }
  }

  test("tagged components carry their kind and line in the DOM") {
    val s = story("button/variants")
    val m = mount(s.render())
    settle().map { _ =>
      val tagged = m.queryAll("[data-src-kind=Button]")
      tagged.size shouldBe 6
      tagged.head.getAttribute("data-src-line") shouldBe s.tags.head.line.toString
    }
  }

  test("a story that is a class has chips that point at its parts") {
    val s     = StartStories.app
    val src   = s.source.get
    val lines = src.code.split("\n").toSeq
    s.tags.map(t => (t.kind, lines(t.line - src.startLine).trim.takeWhile(_ != '('))) shouldBe
      Seq("Input" -> "Input", "Button" -> "Button")
    val m = mount(StoryView(Rx.variable(s), Rx.variable(ViewMode.Split), embed = false))
    settle().map { _ =>
      m.queryAll(".chip").map(_.textContent) shouldBe Seq("Input", "Button")
      fireEvent.mouseEnter(m.queryAll(".chip").head)
      m.queryAll(".code-line.is-lit").map(_.getAttribute("data-line")) shouldBe
        Seq(s.tags.head.line.toString)
      m.get(".inspect-label").textContent shouldContain s"Input · L${s.tags.head.line}"
    }
  }

  private def splitView(id: String): Mounted = mount(
    StoryView(Rx.variable(story(id)), Rx.variable(ViewMode.Split), embed = false)
  )

  test("a chip marks its component's lines") {
    val m = splitView("dialog/basic")
    settle().map { _ =>
      val chip = m.queryAll(".chip").find(_.textContent == "Dialog").get
      fireEvent.mouseEnter(chip)
      val dialogLine = story("dialog/basic").linesOf("Dialog").head.toString
      m.queryAll(".code-line.is-lit").map(_.getAttribute("data-line")) shouldBe Seq(dialogLine)
      fireEvent.mouseLeave(chip)
      m.queryAll(".code-line.is-lit").size shouldBe 0
    }
  }

  test("hovering a code line outlines what it creates, with its name and line") {
    val m = splitView("button/variants")
    settle().map { _ =>
      val line = story("button/variants").tags.head.line
      fireEvent.mouseEnter(m.get(s".code-line[data-line='${line}']"))
      val labels = m.queryAll(".inspect-label").map(_.textContent)
      labels.size shouldBe 1
      labels.head shouldContain s"Button · L${line}"
    }
  }

  test("with Inspect on, hovering the preview marks the line that made the part") {
    val m = splitView("button/variants")
    settle().map { _ =>
      fireEvent.click(m.get("[aria-label=Inspect]"))
      val button = m.get(".story-stage .uni-button")
      fireEvent.mouseMove(button)
      val line = button.closest("[data-src-line]").getAttribute("data-src-line")
      m.queryAll(".code-line.is-lit").map(_.getAttribute("data-line")) shouldBe Seq(line)
    }
  }

  test("a playground writes its props into the code and the preview") {
    val s = story("button/props")
    s.kinds shouldBe Seq("Button")
    val pg = s
      .playground
      .get
      .asInstanceOf[Playground[example.gallery.stories.ControlStories.ButtonProps]]
    var code = ""
    s.code.run(c => code = c)
    code shouldContain "Button(\"Save\")"
    pg.props
      .update(_.copy(label = "Send", variant = wvlet.uni.ui.ButtonVariant.Danger, disabled = true))
    code shouldContain "Button(\"Send\")"
    code shouldContain ".withVariant(ButtonVariant.Danger)"
    code shouldContain ".withDisabled(true)"
    val m = mount(s.render())
    m.get(".uni-button").textContent shouldBe "Send"
    pg.reset()
    m.get(".uni-button").textContent shouldBe "Save"
  }

  test("the agent view lists what an agent sees and runs its actions") {
    val m = mount(
      StoryView(Rx.variable(story("select/basic")), Rx.variable(ViewMode.Agent), embed = false)
    )
    settle()
      .flatMap(_ => settle())
      .map { _ =>
        m.queryAll(".agent-kind").map(_.textContent) shouldContain "select"
        fireEvent.click(m.queryAll(".agent-chip").find(_.textContent == "Large").get)
        m.get(".story-stage .demo-note").textContent shouldBe "Size: Large"
      }
  }

  test("the event log lists each change with who made it") {
    val m = mount(
      StoryView(Rx.variable(story("select/basic")), Rx.variable(ViewMode.Agent), embed = false)
    )
    settle()
      .flatMap(_ => settle())
      .map { _ =>
        fireEvent.click(m.queryAll(".agent-chip").find(_.textContent == "Small").get)
        val row = m.get(".event-row")
        row.querySelector(".event-value").textContent shouldBe "Medium → Small"
        row.querySelector(".event-source").textContent shouldBe "agent"
      }
  }

  test("the parts table lists the data-slot parts the examples render") {
    val m = mount(PageView(page("tabs"), None, ViewMode.Preview))
    waitMs(400).map { _ =>
      val slots = m
        .queryAll("#parts .ref-table tbody tr")
        .map(_.querySelectorAll("code")(1).textContent)
      slots shouldContain "tab-panel"
      slots shouldContain "tab"
    }
  }

  test("the page header folds when scrolled and its links mark the section shown") {
    val m = mount(
      div(
        cls       -> "gallery-main",
        styleAttr -> "height: 400px; overflow: auto",
        PageView(page("button"), None, ViewMode.Preview)
      )
    )
    val hero    = m.get(".story-hero")
    val main    = m.get(".gallery-main")
    def current = m.queryAll(".page-toc__link[aria-current='true']").map(_.textContent)
    current shouldBe Seq("Variants and sizes")
    hero.classList.contains("is-stuck") shouldBe false
    waitMs(50).flatMap { _ =>
      // A link scrolls to its section, also when the URL already names it
      fireEvent.click(m.queryAll(".page-toc__link").find(_.textContent == "API").get)
      current shouldBe Seq("API")
      waitMs(100).flatMap { _ =>
        (main.scrollTop > PageHeader.foldAt) shouldBe true
        hero.classList.contains("is-stuck") shouldBe true
        current shouldBe Seq("API")
        main.scrollTop = 0
        waitMs(100).map { _ =>
          hero.classList.contains("is-stuck") shouldBe false
          current shouldBe Seq("Variants and sizes")
        }
      }
    }
  }

  test("Get started and Colors fold their header too, so it never covers the page") {
    def check(view: RxElement, link: String, first: String) =
      val m = mount(div(cls -> "gallery-main", styleAttr -> "height: 400px; overflow: auto", view))
      val hero    = m.get(".story-hero")
      def current = m.queryAll(".page-toc__link[aria-current='true']").map(_.textContent)
      current shouldBe Seq(first)
      waitMs(50).flatMap { _ =>
        fireEvent.click(m.queryAll(".page-toc__link").find(_.textContent == link).get)
        waitMs(100).map { _ =>
          hero.classList.contains("is-stuck") shouldBe true
          current shouldBe Seq(link)
        }
      }
    check(StartStories.page.view(Rx.variable(ColorScheme.Light)), "5. Run", "1. Build").flatMap(_ =>
      check(
        ColorsView(Rx.variable(ColorScheme.System)),
        ColorsPage.groups.last.title,
        ColorsPage.groups.head.title
      )
    )
  }

  test("a page opened in a scrolled gallery folds its header without waiting for a scroll") {
    val view = Rx.variable[RxElement](StartStories.page.view(Rx.variable(ColorScheme.Light)))
    val m    = mount(div(cls -> "gallery-main", styleAttr -> "height: 400px; overflow: auto", view))
    val main = m.get(".gallery-main")
    waitMs(50).flatMap { _ =>
      main.scrollTop = 600
      waitMs(100).flatMap { _ =>
        m.get(".story-hero").classList.contains("is-stuck") shouldBe true
        // The next page opens at the same scroll position, so no scroll event follows
        view := ColorsView(Rx.variable(ColorScheme.System))
        waitMs(100).map { _ =>
          (main.scrollTop > 100) shouldBe true
          m.get(".story-hero").classList.contains("is-stuck") shouldBe true
        }
      }
    }
  }

  test("the accessibility check runs checkPattern on the live components") {
    val m = mount(PageView(page("tabs"), None, ViewMode.Preview))
    waitFor(5000)(m.queryAll(".a11y-row").nonEmpty).map { _ =>
      val rows = m.queryAll(".a11y-row")
      (rows.size > 0) shouldBe true
      rows.forall(_.classList.contains("a11y-row--pass")) shouldBe true
    }
  }

  /**
    * Polls `cond` every 50 ms, up to `ms`, so a test can wait for the Colors page's probe frames.
    */
  private def waitFor(ms: Int)(cond: => Boolean): Rx[Unit] =
    if cond || ms <= 0 then
      Rx.const(())
    else
      waitMs(50).flatMap(_ => waitFor(ms - 50)(cond))

  /** Loads uni-ui.css into the test page, as index.html does in the gallery. */
  private def withUniUiCss[A](body: => Rx[A]): Rx[A] = withCss(UiCssTokens.text)(body)

  private def withCss[A](css: String)(body: => Rx[A]): Rx[A] =
    val style = dom.document.createElement("style")
    style.textContent = css
    dom.document.head.appendChild(style)
    body.tapOn { case _ =>
      style.remove()
    }

  test("the Colors page lists every color variable uni-ui.css declares, once") {
    val names = ColorsPage.tokens.map(_.name)
    names.distinct shouldBe names
    names.toSet shouldBe UiCssTokens.declared.filter(ColorsPage.isColor).toSet
  }

  test("#/colors opens the Colors guide page in the Foundations group") {
    val r = Pages.route("#/colors").get
    r.page.id shouldBe "colors"
    r.example shouldBe None
    r.story shouldBe None
    Pages.groupOf(r.page).map(_.id) shouldBe Some("foundations")
    Pages.all.exists(_.id == "colors") shouldBe false
  }

  test("each swatch shows the light and dark values the cascade resolves") {
    withUniUiCss {
      val m = mount(ColorsView(Rx.variable(ColorScheme.System)))
      def value(token: String, theme: String): String = m
        .get(s"[data-token='${token}'] [data-theme-value='${theme}']")
        .getAttribute("data-copy")
      waitFor(3000)(
        m.querySelector("[data-token='canvas'] [data-theme-value='dark']")
          .exists(_.getAttribute("data-copy").nonEmpty)
      ).map { _ =>
        m.queryAll(".swatch").size shouldBe ColorsPage.tokens.size
        value("canvas", "light") shouldBe "#eef3f4"
        value("canvas", "dark") shouldBe "#061114"
        value("accent", "light") shouldBe "#2e7685"
        value("accent", "dark") shouldBe "#25a7c1"
        // --uni-glow has one value for both themes
        value("glow", "dark") shouldBe "#08bdcb"
        m.get("[data-token='overlay-shadow'] .swatch-shadow").getAttribute("style") shouldContain
          "box-shadow"
      }
    }
  }

  test("each code theme preset sets every code color in light, system dark, and dark") {
    val code = ColorsPage.tokens.map(_.name).filter(_.startsWith("code-"))
    // Innermost rules: the selector after the last brace, then the declarations
    val rules = """([^{}]+)\{([^{}]*)\}""".r.findAllMatchIn(UiCssTokens.text).toSeq
    ColorsPage
      .codeThemes
      .flatMap(_._2)
      .foreach { t =>
        val own = rules.filter(_.group(1).contains(s"[data-code-theme='${t}']"))
        def decls(body: String): Seq[(String, String)] =
          """--uni-([a-z-]+):\s*([^;]+);"""
            .r
            .findAllMatchIn(body)
            .map(d => d.group(1) -> d.group(2))
            .toSeq
        val byScheme =
          own
            .map { r =>
              val sel    = r.group(1)
              val scheme =
                if sel.contains("[data-theme='dark']") then
                  "dark"
                else if sel.contains(":not([data-theme='light'])") then
                  "system-dark"
                else
                  "light"
              scheme -> decls(r.group(2))
            }
            .toMap
        own.size shouldBe 3
        byScheme.keySet shouldBe Set("light", "system-dark", "dark")
        byScheme.values.foreach(d => d.map(_._1) shouldBe code)
        byScheme("system-dark") shouldBe byScheme("dark")
      }
  }

  test("the code theme picker sets data-code-theme, and the code colors follow it") {
    withUniUiCss {
      val root = dom.document.documentElement
      root.removeAttribute("data-code-theme")
      val m               = mount(ColorsView(Rx.variable(ColorScheme.System)))
      def keyword: String =
        dom
          .window
          .getComputedStyle(m.get(".colors-code-sample"))
          .getPropertyValue("--uni-code-keyword")
          .trim
      def pressed: Seq[String] = m
        .queryAll("[data-preset][aria-pressed='true']")
        .map(_.getAttribute("data-preset"))
      pressed shouldBe Seq("default")
      val default = keyword
      fireEvent.click(m.get("button[data-preset='solarized']"))
      root.getAttribute("data-code-theme") shouldBe "solarized"
      pressed shouldBe Seq("solarized")
      keyword shouldNotBe default
      fireEvent.click(m.get("button[data-preset='default']"))
      root.hasAttribute("data-code-theme") shouldBe false
      keyword shouldBe default
      Rx.const(())
    }
  }

  test("the Light and Dark buttons switch the gallery's color scheme") {
    val scheme = Rx.variable(ColorScheme.System)
    val m      = mount(ColorsView(scheme))
    val light  = m.get(".colors-scheme[data-theme='light']")
    val dark   = m.get(".colors-scheme[data-theme='dark']")
    light.getAttribute("aria-pressed") shouldBe "false"
    dark.getAttribute("aria-pressed") shouldBe "false"
    fireEvent.click(dark)
    scheme.get shouldBe ColorScheme.Dark
    dark.getAttribute("aria-pressed") shouldBe "true"
    light.getAttribute("aria-pressed") shouldBe "false"
    fireEvent.click(light)
    scheme.get shouldBe ColorScheme.Light
    light.getAttribute("aria-pressed") shouldBe "true"
    // Pressing the chosen scheme again goes back to the OS setting
    fireEvent.click(light)
    scheme.get shouldBe ColorScheme.System
    light.getAttribute("aria-pressed") shouldBe "false"
  }

  test("clicking a swatch copies its var() and says whether that worked") {
    val m    = mount(ColorsView(Rx.variable(ColorScheme.System)))
    val chip = m.get("[data-token='accent'] .swatch-chip")
    chip.getAttribute("data-copy") shouldBe "var(--uni-accent)"
    fireEvent.click(chip)
    // Headless Chromium may refuse a synthetic click's clipboard write; either way the chip says so
    waitFor(2000)(chip.querySelector(".swatch-status").textContent.nonEmpty).map { _ =>
      Seq("Copied", "Couldn't copy") shouldContain chip.querySelector(".swatch-status").textContent
    }
  }

  test("the gallery shows the Colors page in the sidebar and as an embed") {
    val m = mount(
      Gallery(
        Rx.variable(Pages.route("#/colors").get),
        Rx.variable(ColorScheme.Light),
        Rx.variable(ViewMode.Split),
        embed = false
      )
    )
    settle().map { _ =>
      m.get(".story-title").textContent shouldBe "Colors"
      m.queryAll(".colors-group").size shouldBe ColorsPage.groups.size
      m.queryAll(".nav-story").map(_.textContent) shouldContain "Colors"
      val e = mount(
        Gallery(
          Rx.variable(Pages.route("#/colors").get),
          Rx.variable(ColorScheme.Light),
          Rx.variable(ViewMode.Split),
          embed = true
        )
      )
      e.queryAll(".swatch").size shouldBe ColorsPage.tokens.size
      e.querySelector(".gallery-rail") shouldBe None
    }
  }

  test("an embed follows the hash between an example and the Colors page") {
    val current = Rx.variable(Pages.route("#/button/busy").get)
    val m       = mount(
      Gallery(current, Rx.variable(ColorScheme.Light), Rx.variable(ViewMode.Split), embed = true)
    )
    settle().map { _ =>
      m.get(".story-toolbar__title").textContent shouldBe "Busy"
      current := Pages.route("#/colors").get
      m.queryAll(".swatch").size shouldBe ColorsPage.tokens.size
      current := Pages.route("#/button/disabled").get
      m.queryAll(".swatch").size shouldBe 0
      m.get(".story-toolbar__title").textContent shouldBe "Disabled"
    }
  }

  test("highlighting colors the lines inside a triple-quoted string as a string") {
    val lines = CodeHighlight.lines("val s = \"\"\"\nselect 1\n\"\"\" // done", Language.scala)
    def classes(i: Int): Seq[String] = mount(div(lines(i)))
      .queryAll("span")
      .map(_.getAttribute("class"))
    lines.size shouldBe 3
    classes(0).head shouldBe "uni-code-keyword"
    classes(0).last shouldBe "uni-code-string"
    classes(1) shouldBe Seq("uni-code-string")
    classes(2).last shouldBe "uni-code-comment"
  }

  test("a file's extension picks its language") {
    CodeHighlight.languageOf("build.sbt") shouldBe Language.scala
    CodeHighlight.languageOf("app/Main.scala") shouldBe Language.scala
    CodeHighlight.languageOf("web/index.html") shouldBe Language.html
    CodeHighlight.languageOf("notes.unknown") shouldBe Language.plainText
    CodeHighlight.languageOf("layout") shouldBe Language.plainText
  }

  // The Rx examples

  private def lane(m: Mounted, label: String): dom.Element = m.get(s"[data-lane='${label}']")

  private def marbles(m: Mounted, label: String, kind: String): Seq[String] = lane(m, label)
    .querySelectorAll(s".marble--${kind}")
    .toSeq
    .map(_.textContent)

  private def state(m: Mounted, label: String): String =
    lane(m, label).querySelector(".tl-state").textContent

  private def press(m: Mounted, text: String): Unit = fireEvent.click(
    m.queryAll(".uni-button").find(_.textContent == text).get
  )

  test("the Rx group lists topic pages, without the component reference sections") {
    val rx = Pages.groups.find(_.id == "rx").get
    rx.docs shouldBe "rx/operators"
    rx.pages.map(_.id) shouldBe
      Seq("rx-values", "rx-time", "rx-async", "rx-events", "rx-errors", "rx-lifecycle")
    rx.components.size shouldBe rx.pages.size
    rx.components.foreach(_.isComponent shouldBe false)
    val m = mount(PageView(page("rx-errors"), None, ViewMode.Preview))
    m.querySelector("#api") shouldBe None
    m.queryAll(".page-toc__link--ref").size shouldBe 0
    m.queryAll(".example-section").size shouldBe 2
    m.get(".story-link").getAttribute("href") shouldBe "https://wvlet.org/uni/rx/operators"
    // A page can link to its own docs page instead of its group's
    val events = mount(PageView(page("rx-events"), None, ViewMode.Preview))
    events.get(".story-link").getAttribute("href") shouldBe "https://wvlet.org/uni/rx/events"
  }

  test("each stream's lane shows the events of the docs' trace table") {
    val m = mount(story("rx-events/traces").render())
    settle().map { _ =>
      def events(label: String): Seq[String] = lane(m, label)
        .querySelectorAll(".marble")
        .toSeq
        .map(_.getAttribute("aria-label").takeWhile(c => c != '(' && c != ':'))
      events("Rx.fromSeq(Seq(1, 2, 3))") shouldBe Seq("OnNext", "OnNext", "OnNext", "OnCompletion")
      events("Rx.empty[Int]") shouldBe Seq("OnCompletion")
      events("Rx.single(1)") shouldBe Seq("OnNext", "OnCompletion")
      events("Rx.exception(e)") shouldBe Seq("OnFailure")
      events("….map(boom)") shouldBe Seq("OnNext", "OnError", "OnNext", "OnCompletion")
      marbles(m, "….map(boom)", "next") shouldBe Seq("1", "3")
      events("….filter(_ > 10)") shouldBe Seq("OnCompletion")
      marbles(m, "….take(2)", "next") shouldBe Seq("1", "2")
      marbles(m, "….lastOption", "next") shouldBe Seq("Some(3)")
      marbles(m, "Rx.fromSeq(Seq(1, 2)).concat(Rx.single(3))", "next") shouldBe Seq("1", "2", "3")
      events("Rx.exception(e).concat(Rx.single(3))") shouldBe Seq("OnFailure")
      marbles(m, "….map(boom).materialize", "next").size shouldBe 2
      state(m, "….map(boom).materialize") shouldBe "completed"
      // The lane drops anything after an end, so check the stream itself sends nothing after it
      var seen = Seq.empty[RxEvent]
      RxRunner.runContinuously(Rx.exception[Int](Exception("e")).concat(Rx.single(3)))(ev =>
        seen :+= ev
      )
      seen.size shouldBe 1
    }
  }

  test("a throwing map goes on; a failed source or Future ends; recover replaces both") {
    val m = mount(story("rx-events/kinds").render())
    settle()
      .map { _ =>
        marbles(m, "parsed", "next") shouldBe Seq("1", "3")
        marbles(m, "parsed", "error").size shouldBe 1
        state(m, "parsed") shouldBe "completed"
        marbles(m, "parsed.recover { … => 0 }", "next") shouldBe Seq("1", "0", "3")
        state(m, "failed") shouldBe "failed"
        marbles(m, "failed.recover { … => -1 }", "next") shouldBe Seq("-1")
        state(m, "failed.recover { … => -1 }") shouldBe "completed"
        state(m, "request") shouldBe "live"
      }
      .flatMap(_ => waitMs(700))
      .map { _ =>
        state(m, "request") shouldBe "failed"
        marbles(m, "request.recover { … => -1 }", "next") shouldBe Seq("-1")
        state(m, "request.recover { … => -1 }") shouldBe "completed"
      }
  }

  test("an RxVar sends its value on subscribe, skips an equal one, and ends on stop()") {
    val m = mount(story("rx-events/variable").render())
    settle()
      .map { _ =>
        marbles(m, "counter", "next") shouldBe Seq("0")
        press(m, "counter := counter.get + 1")
        press(m, "counter := counter.get")
        marbles(m, "counter", "next") shouldBe Seq("0", "1")
        press(m, "Subscribe again")
        marbles(m, "a new subscriber", "next") shouldBe Seq("1")
        press(m, "counter := counter.get + 1")
        marbles(m, "a new subscriber", "next") shouldBe Seq("1", "2")
        press(m, "counter.stop()")
        state(m, "counter") shouldBe "completed"
        state(m, "a new subscriber") shouldBe "completed"
        press(m, "Restart")
      }
      .flatMap(_ => settle())
      .map { _ =>
        press(m, "counter.setException(e)")
        state(m, "counter") shouldBe "failed"
        marbles(m, "counter", "next") shouldBe Seq("0")
      }
  }

  test("the timeline draws each value a stream emits, and its latest value") {
    val m = mount(story("rx-values/derived").render())
    settle().map { _ =>
      press(m, "n + 1")
      press(m, "n + 1")
      press(m, "n + 1")
      marbles(m, "n", "next") shouldBe Seq("1", "2", "3", "4")
      marbles(m, "n.filter(_ % 2 == 0)", "next") shouldBe Seq("2", "4")
      marbles(m, "n.scan(0)(_ + _)", "next") shouldBe Seq("1", "3", "6", "10")
      lane(m, "n.map(_ * 10)").querySelector(".tl-value").textContent shouldBe "40"
      state(m, "n") shouldBe "live"
    }
  }

  test("join emits on any change, zip by position") {
    val m = mount(story("rx-values/join-zip").render())
    settle().map { _ =>
      press(m, "a + 1")
      press(m, "a + 1")
      press(m, "b + 10")
      marbles(m, "Rx.join(a, b)", "next") shouldBe Seq("(1,10)", "(2,10)", "(3,10)", "(3,20)")
      marbles(m, "Rx.zip(a, b)", "next") shouldBe Seq("(1,10)", "(2,20)")
    }
  }

  test("an RxVar skips an equal value; forceSet emits it") {
    val m = mount(story("rx-values/equal").render())
    settle().map { _ =>
      press(m, "name := name.get")
      marbles(m, "name", "next") shouldBe Seq("Ada")
      press(m, "name.forceSet(name.get)")
      marbles(m, "name", "next") shouldBe Seq("Ada", "Ada")
    }
  }

  test("an OnError passes and the stream goes on; run stops at the first error") {
    val m = mount(story("rx-errors/resume").render())
    settle().map { _ =>
      press(m, "n + 1")
      press(m, "n + 1")
      press(m, "n + 1")
      marbles(m, "checked, with runContinuously", "next") shouldBe Seq("1", "2", "4")
      marbles(m, "checked, with runContinuously", "error").size shouldBe 1
      state(m, "checked, with runContinuously") shouldBe "live"
      marbles(m, "checked.recover { case _ => -1 }", "next") shouldBe Seq("1", "2", "-1", "4")
      marbles(m, "checked, with run", "next") shouldBe Seq("1", "2")
      marbles(m, "checked, with run", "failed").size shouldBe 1
      state(m, "checked, with run") shouldBe "failed"
      m.get(".demo-note").textContent shouldBe "DOM binding: 4"
    }
  }

  test("a failed source ends every lane; recover and recoverWith end with a success") {
    val m = mount(story("rx-errors/terminal").render())
    settle()
      .map { _ =>
        press(m, "Next value")
        press(m, "setException")
        press(m, "Next value")
        marbles(m, "feed", "next") shouldBe Seq("live 1", "live 2")
        state(m, "feed") shouldBe "failed"
        marbles(m, "feed.recover { … }", "next").last shouldBe "lost: down"
        state(m, "feed.recover { … }") shouldBe "completed"
        marbles(m, "feed.recoverWith { … }", "next").takeRight(2) shouldBe
          Seq("cached 1", "cached 2")
        state(m, "feed.recoverWith { … }") shouldBe "completed"
        press(m, "Restart")
      }
      .flatMap(_ => settle())
      .map { _ =>
        // A new variable, and new lanes
        marbles(m, "feed", "next") shouldBe Seq("live 1")
        state(m, "feed") shouldBe "live"
      }
  }

  test("take(3) and stop() end a stream") {
    val m = mount(story("rx-lifecycle/end").render())
    settle().map { _ =>
      press(m, "n + 1")
      press(m, "n + 1")
      state(m, "n.take(3)") shouldBe "completed"
      state(m, "n") shouldBe "live"
      press(m, "n.stop()")
      state(m, "n") shouldBe "completed"
      state(m, "n.map(_ * 10)") shouldBe "completed"
    }
  }

  test("flatMap cancels the previous request when a newer query arrives") {
    val m = mount(story("rx-async/switch").render())
    settle()
      .flatMap { _ =>
        val input = m.get("input")
        fireEvent.input(input, "a")
        fireEvent.input(input, "ab")
        waitMs(800)
      }
      .map { _ =>
        marbles(m, "results", "next") shouldBe Seq("hits for ab")
        marbles(m, "cancelled", "next") shouldBe Seq("a")
      }
  }

  test("debounce searches once typing stops, and a cleared query cancels the search") {
    val m = mount(story("rx-async/debounce").render())
    settle()
      .flatMap { _ =>
        val input = m.get("input")
        fireEvent.input(input, "a")
        fireEvent.input(input, "ab")
        waitMs(2300)
      }
      .flatMap { _ =>
        marbles(m, "searches", "next") shouldBe Seq("ab")
        marbles(m, "results", "next") shouldBe Seq("hits for ab")
        fireEvent.input(m.get("input"), "abc")
        waitMs(1000)
      }
      .flatMap { _ =>
        fireEvent.input(m.get("input"), "")
        waitMs(2300)
      }
      .map { _ =>
        marbles(m, "searches", "next") shouldBe Seq("ab", "abc")
        marbles(m, "results", "next") shouldBe Seq("hits for ab")
      }
  }

  test("changes emits a derived name only when it differs") {
    val m = mount(story("rx-values/changes").render())
    settle().map { _ =>
      press(m, "visits + 1")
      press(m, "Grace")
      press(m, "visits + 1")
      marbles(m, "state.map(_._1)", "next") shouldBe Seq("Ada", "Ada", "Grace", "Grace")
      marbles(m, "state.map(_._1).changes", "next") shouldBe Seq("Ada", "Grace")
    }
  }

  test("sampleFrame emits the last of a burst on the next frame") {
    val m = mount(story("rx-time/frame").render())
    settle()
      .flatMap(_ => waitFrame())
      .flatMap { _ =>
        press(m, "3 updates at once")
        waitFrame()
      }
      .map { _ =>
        marbles(m, "n", "next") shouldBe Seq("0", "1", "2", "3")
        marbles(m, "n.sampleFrame", "next") shouldBe Seq("0", "3")
      }
  }

  test("a failed Rx.future ends the plain flatMap; recover inside keeps the other going") {
    val m = mount(story("rx-async/future").render())
    settle()
      .flatMap { _ =>
        press(m, "Fail the next request")
        press(m, "Request")
        waitMs(700)
      }
      .map { _ =>
        state(m, "sent.flatMap(n => Rx.future(fetch(n)))") shouldBe "failed"
        state(m, "… Rx.future(fetch(n)).recover { … }") shouldBe "live"
        marbles(m, "… Rx.future(fetch(n)).recover { … }", "next") shouldBe Seq("no reply 1")
      }
  }

  test("timeout gives a slow reply 1 second, and recover turns the timeout into a value") {
    val m = mount(story("rx-time/timeout").render())
    settle()
      .flatMap { _ =>
        press(m, "Slow (2 s)")
        waitMs(1200)
      }
      .map { _ =>
        marbles(m, "replies", "next") shouldBe Seq("timed out")
      }
  }

  test("the tracker lists each subscription until it is cancelled") {
    val m = mount(story("rx-lifecycle/tracker").render())
    press(m, "subscribe")
    press(m, "subscribe")
    m.queryAll(".demo-list li").size shouldBe 2
    press(m, "counter + 1")
    m.get(".demo-note").textContent shouldBe "handler calls: 4"
    press(m, "cancel the newest")
    m.queryAll(".demo-list li").size shouldBe 1
    m.get(".demo-list li").textContent shouldContain "runContinuously MapOp"
  }

  test("the Rx examples cancel every subscription they start when they unmount") {
    val tracker = RxTracker.startGlobal(captureStackTrace = false)
    try
      val before = tracker.activeCount
      Pages
        .find("rx-lifecycle")
        .toSeq
        .flatMap(_.examples)
        .foreach { s =>
          val m = mount(s.render())
          m.queryAll(".uni-button").filter(_.textContent == "subscribe").foreach(fireEvent.click(_))
          m.unmount()
        }
      tracker.activeCount shouldBe before
    finally
      RxTracker.stopGlobal()
  }

end GalleryTest
