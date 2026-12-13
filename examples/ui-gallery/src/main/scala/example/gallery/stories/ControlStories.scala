package example.gallery.stories

import example.gallery.{A11yCheck, ApiDoc, ComponentPage, Control, Story}
import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*

import scala.language.implicitConversions

/**
  * Each example is one `inline def` inside a `// #region <page>/<example>` block. The gallery shows
  * that block as the example's code, so keep everything the demo needs inside it.
  */
object ControlStories:

  // #region button/variants
  inline def buttonVariants: RxElement =
    val clicks = Rx.variable(0)

    div(
      cls -> "demo-stack",
      div(
        cls -> "demo-row",
        Button("Default").onClick(() => clicks.update(_ + 1)),
        Button("Primary").primary.onClick(() => clicks.update(_ + 1)),
        Button("Ghost").ghost.onClick(() => clicks.update(_ + 1)),
        Button("Danger").danger.onClick(() => clicks.update(_ + 1))
      ),
      div(
        cls -> "demo-row",
        Button("Small").small.onClick(() => clicks.update(_ + 1)),
        Button("Small primary").primary.small.onClick(() => clicks.update(_ + 1))
      ),
      p(cls -> "demo-note", clicks.map(n => s"Clicked ${n} times"))
    )
  end buttonVariants
  // #endregion

  // #region button/disabled
  inline def buttonDisabled: RxElement =
    val agreed = Rx.variable(false)

    div(
      cls -> "demo-row",
      Button("Continue").primary.withDisabled(agreed.map(!_)),
      Button(
        agreed.map(a =>
          if a then
            "Withdraw"
          else
            "I agree"
        )
      ).ghost.onClick(() => agreed.update(!_))
    )
  end buttonDisabled
  // #endregion

  // #region button/busy
  inline def buttonBusy: RxElement =
    val saving = Rx.variable(false)
    val saved  = Rx.variable(0)

    def save(): Unit =
      saving := true
      dom
        .window
        .setTimeout(
          () =>
            saving := false
            saved.update(_ + 1)
          ,
          1500
        )

    div(
      cls -> "demo-row",
      Button(
        saving.map(s =>
          if s then
            "Saving…"
          else
            "Save"
        )
      ).primary.withDisabled(saving).onClick(() => save()),
      span(cls -> "demo-note", saved.map(n => s"Saved ${n} times"))
    )
  end buttonBusy
  // #endregion

  // #region button/icon
  inline def buttonIcon: RxElement =
    val starred = Rx.variable(false)

    div(
      cls -> "demo-row",
      Tooltip(
        starred.map(s =>
          if s then
            "Unstar"
          else
            "Star"
        ),
        trigger = IconButton(
          "Star",
          span(
            starred.map(s =>
              if s then
                "★"
              else
                "☆"
            )
          )
        ).onClick(() => starred.update(!_))
      ),
      Tooltip("Close", trigger = IconButton("Close", span("✕"))),
      span(cls -> "demo-note", "An IconButton's label is its accessible name and its tooltip.")
    )
  end buttonIcon
  // #endregion

  // #region button/props
  case class ButtonProps(
      label: String = "Save",
      variant: ButtonVariant = ButtonVariant.Primary,
      size: ButtonSize = ButtonSize.Medium,
      disabled: Boolean = false
  )

  inline def buttonProps(p: ButtonProps): RxElement = Button(p.label)
    .withVariant(p.variant)
    .withSize(p.size)
    .withDisabled(p.disabled)
  // #endregion

  // #region input/basic
  inline def inputBasic: RxElement =
    val name = Rx.variable("")

    div(
      cls -> "demo-stack demo-narrow",
      Input(name).withLabel("Name").withPlaceholder("Ada Lovelace"),
      p(
        cls -> "demo-note",
        name.map(n =>
          if n.isEmpty then
            "Type a name"
          else
            s"Hello, ${n}!"
        )
      )
    )
  end inputBasic
  // #endregion

  // #region input/validation
  inline def inputValidation: RxElement =
    val email   = Rx.variable("")
    val invalid = email.map(e => e.nonEmpty && !e.matches("""[^@\s]+@[^@\s]+\.[^@\s]+"""))

    div(
      cls -> "demo-stack demo-narrow",
      Input(email)
        .withType("email")
        .withLabel("Email")
        .withPlaceholder("ada@example.com")
        .withInvalid(invalid),
      p(
        cls -> "demo-note",
        invalid.map(bad =>
          if bad then
            "That doesn't look like an email address"
          else
            "aria-invalid follows the check"
        )
      )
    )
  end inputValidation
  // #endregion

  // #region input/types
  inline def inputTypes: RxElement =
    val password = Rx.variable("")
    val quantity = Rx.variable("1")

    div(
      cls -> "demo-stack demo-narrow",
      Input(password).withType("password").withLabel("Password"),
      Input(quantity).withType("number").withLabel("Quantity"),
      p(
        cls -> "demo-note",
        Rx.join(password, quantity).map((pw, q) => s"${pw.length} characters · quantity ${q}")
      )
    )
  end inputTypes
  // #endregion

  // #region input/states
  inline def inputStates: RxElement =
    val locked = Rx.variable(true)

    div(
      cls -> "demo-stack demo-narrow",
      Input(Rx.variable("ada@example.com"))
        .withLabel("Read-only: select and copy, not edit")
        .withReadOnly(true),
      Input(Rx.variable("Workspace")).withLabel("Disabled until unlocked").withDisabled(locked),
      Button(
        locked.map(l =>
          if l then
            "Unlock"
          else
            "Lock"
        )
      ).ghost.small.onClick(() => locked.update(!_))
    )
  end inputStates
  // #endregion

  // #region input/shared
  inline def inputShared: RxElement =
    val title = Rx.variable("Untitled")

    div(
      cls -> "demo-stack demo-narrow",
      Input(title).withLabel("Title"),
      Input(title).withLabel("The same RxVar"),
      p(cls -> "demo-note", "Both fields write to one RxVar, so each follows the other.")
    )
  end inputShared
  // #endregion

  // #region input/props
  case class InputProps(
      label: String = "Email",
      placeholder: String = "ada@example.com",
      invalid: Boolean = false,
      disabled: Boolean = false,
      readOnly: Boolean = false
  )

  inline def inputProps(p: InputProps): RxElement = Input(Rx.variable(""))
    .withLabel(p.label)
    .withPlaceholder(p.placeholder)
    .withInvalid(Rx.const(p.invalid))
    .withDisabled(p.disabled)
    .withReadOnly(p.readOnly)
  // #endregion

  // #region textarea/counter
  inline def textareaCounter: RxElement =
    val text  = Rx.variable("")
    val limit = 140

    div(
      cls -> "demo-stack demo-narrow",
      Textarea(text)
        .withLabel("Status")
        .withRows(4)
        .withPlaceholder("What's new?")
        .withInvalid(text.map(_.length > limit)),
      p(cls -> "demo-note", text.map(t => s"${t.length} / ${limit}"))
    )
  end textareaCounter
  // #endregion

  // #region textarea/read-only
  inline def textareaReadOnly: RxElement = div(
    cls -> "demo-stack demo-narrow",
    Textarea(Rx.variable("Release notes are generated from merged pull requests."))
      .withLabel("Generated notes")
      .withRows(3)
      .withReadOnly(true)
  )
  // #endregion

  // #region code-editor/sql
  inline def codeEditorSql: RxElement =
    val query = Rx.variable(
      "-- Press Mod-Enter to run\nselect id, name\n  from users\n where age > 20"
    )
    val ran = Rx.variable("Not run yet")
    // Mark the line of each `where` clause, as a linter might
    val markers = query.map(
      _.split("\n", -1)
        .zipWithIndex
        .collect {
          case (l, i) if l.trim.startsWith("where") =>
            LineMarker(i + 1, "info", "Filter: runs before the projection", clickable = true)
        }
        .toSeq
    )

    div(
      cls -> "demo-stack",
      div(
        style := "height: 180px;",
        CodeEditor(query)
          .withLanguage(wvlet.uni.text.syntax.Language.sql)
          .withLabel("SQL query")
          .withLineNumbers()
          .withMarkers(markers)
          .onMarkerClick(i => ran := s"Clicked marker ${i}")
          .withKeyBinding("Mod-Enter", () => ran := s"Ran ${query.get.linesIterator.size} lines")
      ),
      p(cls -> "demo-note", ran)
    )
  end codeEditorSql
  // #endregion

  // #region code-editor/completion
  inline def codeEditorCompletion: RxElement =
    import wvlet.uni.text.syntax.*
    val tables = Map("users" -> Seq("id", "name", "age"), "orders" -> Seq("id", "user_id", "total"))
    val functions = Seq(
      "count" -> "(x) -> bigint",
      "sum"   -> "(x) -> double",
      "lower" -> "(s) -> varchar"
    )
    val docs = Map(
      "select" -> "**SELECT** picks the columns of the result.",
      "from"   -> "**FROM** names the tables to read.",
      "count"  -> "`count(x) -> bigint`\n\nThe number of rows where `x` is not null.",
      "users"  -> "Table **users**: `id`, `name`, `age`"
    )
    def wordAround(text: String, offset: Int): (Int, Int) =
      val isWord = (c: Char) => c.isLetterOrDigit || c == '_'
      var s      = offset
      while s > 0 && isWord(text.charAt(s - 1)) do
        s -= 1
      var e = offset
      while e < text.length && isWord(text.charAt(e)) do
        e += 1
      (s, e)

    val support =
      new LanguageSupport:
        override def triggerCharacters                   = Set('.')
        override def complete(text: String, offset: Int) =
          val (start, _) = wordAround(text, offset)
          val items      =
            if start > 0 && text.charAt(start - 1) == '.' then
              // After `table.`, the table's columns
              val (ts, _) = wordAround(text, start - 1)
              tables
                .getOrElse(text.substring(ts, start - 1), Seq.empty)
                .map(CompletionItem(_, CompletionKind.Field))
            else
              tables.keys.toSeq.map(CompletionItem(_, CompletionKind.Struct)) ++
                functions.map((f, sig) =>
                  CompletionItem(f, CompletionKind.Function, sig, Some(s"${f}($$0)"))
                ) ++ Seq("select", "from", "where").map(CompletionItem(_, CompletionKind.Keyword))
          Rx.const(items)
        override def hover(text: String, offset: Int) =
          val (s, e) = wordAround(text, offset)
          Rx.const(docs.get(text.substring(s, e).toLowerCase).map(HoverInfo(_).withRange(s, e)))

    val query = Rx.variable("select count(*)\n  from users\n where users.")
    div(
      style := "height: 160px;",
      CodeEditor(query)
        .withLanguage(Language.sql.withSupport(support))
        .withLabel("SQL query with completion")
        .withLineNumbers()
    )
  end codeEditorCompletion
  // #endregion

  // #region code-editor/languages
  inline def codeEditorLanguages: RxElement =
    import wvlet.uni.text.syntax.Language
    val samples = Seq(
      "Markdown" -> (
        Language.markdown,
        """# Release notes
          |
          |Run the **server** with `sbt`:
          |
          |```bash
          |export PORT=8080
          |sbt "server/run $PORT"
          |```
          |
          |```scala
          |@main def hello(name: String) = println(s"Hello ${name}")
          |```""".stripMargin
      ),
      "Scala" -> (
        Language.scala,
        """/** A user and their greeting */
          |case class User(name: String, age: Int):
          |  def greet: String = s"Hello, ${name}!"
          |
          |val users = List(User("Ada", 36), User("Alan", 41))
          |users.filter(_.age > 40).map(_.greet)""".stripMargin
      ),
      "YAML" -> (
        Language.yaml,
        """name: CI
          |on: [push, pull_request]
          |jobs:
          |  test:
          |    runs-on: ubuntu-latest
          |    steps:
          |      - uses: actions/checkout@v4
          |      - run: |
          |          ./sbt test # every module
          |        env:
          |          NOTE: "runs on
          |            every push"""".stripMargin
      ),
      "Shell" -> (
        Language.shell,
        """#!/bin/sh
          |kind=$(case "$1" in
          |  *.md) echo markdown ;;
          |  *) echo text ;;
          |esac)
          |cat <<EOF
          |File $1 is ${kind}
          |EOF""".stripMargin
      ),
      "Python" -> (
        Language.python,
        "@dataclass\nclass Point:\n    \"\"\"A point on a plane.\"\"\"\n    x: float = 0.0\n    y: float = 0.0\n\n    def norm(self) -> float:\n        return (self.x ** 2 + self.y ** 2) ** 0.5  # length\n\nprint(f\"{Point(3, 4).norm():.1f}\")"
      ),
      "TypeScript" -> (
        Language.typescript,
        """import { useState } from "react";
          |
          |export function Counter({ start }: { start: number }) {
          |  const [n, setN] = useState<number>(start);
          |  const valid = /^[0-9]+$/.test(`${n}`);
          |  return (
          |    <button className="counter" onClick={() => setN(n + 1)}>
          |      Clicked {n} times
          |    </button>
          |  );
          |}""".stripMargin
      ),
      "Java" -> (
        Language.java,
        """/** A shape with an area */
          |public sealed interface Shape permits Circle {
          |  double area();
          |}
          |
          |record Circle(double r) implements Shape {
          |  @Override
          |  public double area() { return Math.PI * r * r; }
          |}""".stripMargin
      ),
      "Kotlin" -> (
        Language.kotlin,
        "data class User(val name: String, val age: Int = 0)\n\nfun String.shout(): String = uppercase() + \"!\"\n\nfun main() {\n    val users = listOf(User(\"Ada\", 36), User(\"Alan\"))\n    println(\"${users.size} users: ${users.map { it.name.shout() }}\")\n}"
      ),
      "HTML" -> (
        Language.html,
        """<!DOCTYPE html>
          |<html lang="en">
          |  <head>
          |    <style>
          |      body { margin: 0; font: 14px/1.5 sans-serif; }
          |    </style>
          |  </head>
          |  <body>
          |    <!-- The greeting -->
          |    <p class="hello">Hello &amp; welcome</p>
          |    <script>
          |      document.querySelector(".hello").title = `Hi ${navigator.language}`;
          |    </script>
          |  </body>
          |</html>""".stripMargin
      ),
      "CSS" -> (
        Language.css,
        """/* Buttons */
          |:root { --accent: #0b6bcb; }
          |
          |.btn:hover > a {
          |  color: var(--accent);
          |  margin: -2px 0 !important;
          |}
          |
          |@media (max-width: 600px) {
          |  .btn { width: calc(100% - 16px); }
          |}""".stripMargin
      ),
      "XML" -> (
        Language.xml,
        """<?xml version="1.0" encoding="UTF-8"?>
          |<project>
          |  <!-- Build settings -->
          |  <name>uni</name>
          |  <dependency scope="test"
          |              version="1.0"/>
          |  <notes><![CDATA[ a < b && c ]]></notes>
          |</project>""".stripMargin
      ),
      "TOML" -> (
        Language.toml,
        "title = \"Uni\"\n\n[owner]\nname = \"Ada\"\nborn = 1815-12-10\n\n[server.http]\nports = [\n  8080,\n  8443, # TLS\n]\nnotes = \"\"\"\nRuns on every push\n\"\"\""
      ),
      "INI" -> (
        Language.ini,
        """; Editor settings
          |[core]
          |editor = vim
          |autocrlf = false
          |
          |[user]
          |name = Ada # the user""".stripMargin
      )
    )
    // One editor text per language, so edits stay when you switch back
    val editors =
      samples
        .map { case (name, (language, text)) =>
          name -> (language, Rx.variable(text))
        }
        .toMap
    val names  = samples.map(_._1)
    val choice = Rx.variable(names.head)

    div(
      cls -> "demo-stack",
      Select(choice, options = names, optionLabel = s => s).withLabel("Language"),
      choice.map { name =>
        val (language, text) = editors(name)
        div(
          style := "height: 360px;",
          CodeEditor(text).withLanguage(language).withLabel(s"${name} source").withLineNumbers()
        )
      }
    )
  end codeEditorLanguages
  // #endregion

  // #region code-editor/auto-height
  inline def codeEditorAutoHeight: RxElement =
    val json = Rx.variable("{\"name\": \"uni\", \"tags\": [\"scala\", \"ui\"]}")

    div(
      cls -> "demo-stack",
      CodeEditor(json)
        .withLanguage(wvlet.uni.text.syntax.Language.json)
        .withLabel("JSON")
        .withAutoHeight(40, 200)
        .withWordWrap()
    )
  end codeEditorAutoHeight
  // #endregion

  // #region tabs/basic
  enum Pane:
    case Overview
    case Activity
    case Settings

  inline def tabsBasic: RxElement =
    val selected = Rx.variable(Pane.Overview)
    val list     = TabList(
      selected,
      label = "Project",
      tabs = Seq(
        Tab(Pane.Overview, "Overview"),
        Tab(Pane.Activity, "Activity", Badge("3").withTone(BadgeTone.Accent)),
        Tab(Pane.Settings, "Settings")
      )
    )

    div(
      cls -> "demo-stack",
      list,
      TabPanel(list, render = pane => div(cls -> "demo-panel", s"The ${pane} tab's content"))
    )
  end tabsBasic
  // #endregion

  // #region tabs/controlled
  inline def tabsControlled: RxElement =
    val steps = Seq("Account", "Profile", "Review")
    val step  = Rx.variable("Account")
    val list  = TabList(step, label = "Steps", tabs = steps.map(s => Tab(s, s)))

    def move(by: Int): Unit =
      val i = (steps.indexOf(step.get) + by).max(0).min(steps.size - 1)
      step := steps(i)

    div(
      cls -> "demo-stack",
      list,
      TabPanel(list, render = s => div(cls -> "demo-panel", s"Step: ${s}")),
      div(
        cls -> "demo-row",
        Button("Back").ghost.onClick(() => move(-1)),
        Button("Next").primary.onClick(() => move(1))
      )
    )
  end tabsControlled
  // #endregion

  // #region tabs/guard
  inline def tabsGuard: RxElement =
    val tab     = Rx.variable("Draft")
    val unsaved = Rx.variable(true)
    val list    = TabList(
      tab,
      label = "Editor",
      tabs = Seq(Tab("Draft", "Draft"), Tab("Preview", "Preview"))
    ).onChange(d =>
      if unsaved.get && d.value == "Preview" then
        d.cancel()
    )

    div(
      cls -> "demo-stack",
      list,
      TabPanel(list, render = t => div(cls -> "demo-panel", s"${t}")),
      div(
        cls -> "demo-row",
        Button(
          unsaved.map(u =>
            if u then
              "Save draft"
            else
              "Saved"
          )
        ).primary.withDisabled(unsaved.map(!_)).onClick(() => unsaved := false),
        span(
          cls -> "demo-note",
          unsaved.map(u =>
            if u then
              "Preview is blocked until you save"
            else
              "Preview is open"
          )
        )
      )
    )
  end tabsGuard
  // #endregion

  // #region badge/tones
  inline def badgeTones: RxElement = div(
    cls -> "demo-row",
    Badge("Neutral"),
    Badge("Accent").withTone(BadgeTone.Accent),
    Badge("Danger").withTone(BadgeTone.Danger),
    span(
      cls -> "demo-row",
      Badge.dot("New output"),
      span(cls -> "demo-note", "a dot, named for screen readers")
    )
  )
  // #endregion

  // #region badge/count
  inline def badgeCount: RxElement =
    val unread = Rx.variable(2)

    div(
      cls -> "demo-row",
      span("Inbox"),
      Badge(unread.map(_.toString)).withTone(BadgeTone.Accent),
      Button("New message").ghost.small.onClick(() => unread.update(_ + 1)),
      Button("Mark all read").ghost.small.onClick(() => unread := 0)
    )
  end badgeCount
  // #endregion

  // #region badge/kbd
  inline def badgeKbd: RxElement = div(
    cls -> "demo-stack",
    div(cls -> "demo-row", Kbd("⌘"), Kbd("K"), span(cls -> "demo-note", "Search")),
    div(cls -> "demo-row", Kbd("⌘"), Kbd("B"), span(cls -> "demo-note", "Toggle the sidebar")),
    div(cls -> "demo-row", Kbd("Esc"), span(cls -> "demo-note", "Close the top overlay"))
  )
  // #endregion

  val pages: Seq[ComponentPage] = Seq(
    ComponentPage(
      "button",
      "Button",
      "A <button type=\"button\"> with variants, sizes, a disabled state bound to an Rx, and an icon-only form.",
      Seq(
        Story("button/variants", "Variants and sizes", "Press any button: the count goes up.")(
          buttonVariants
        ),
        Story("button/disabled", "Disabled", "Continue stays disabled until you press I agree.")(
          buttonDisabled
        ),
        Story(
          "button/busy",
          "Busy",
          "Press Save. It disables itself for 1.5 seconds while it saves."
        )(buttonBusy),
        Story(
          "button/icon",
          "Icon buttons",
          "Hover or focus a button for its tooltip; press the star to toggle it."
        )(buttonIcon),
        Story.playground(
          "button/props",
          "Props",
          "Change the props above the preview; the code follows.",
          ButtonProps(),
          Seq(
            Control.text("label", _.label, (p, v) => p.copy(label = v)),
            Control.choice(
              "variant",
              ButtonVariant.values.toSeq,
              _.variant,
              (p, v) => p.copy(variant = v),
              v => s"ButtonVariant.${v}"
            ),
            Control.choice(
              "size",
              ButtonSize.values.toSeq,
              _.size,
              (p, v) => p.copy(size = v),
              v => s"ButtonSize.${v}"
            ),
            Control.toggle("disabled", _.disabled, (p, v) => p.copy(disabled = v))
          )
        )((p: ButtonProps) => buttonProps(p))
      ),
      ApiDoc.of[Button],
      a11yNote =
        "A native <button>: Enter and Space press it. IconButton needs its label, which becomes aria-label."
    ),
    ComponentPage(
      "input",
      "Input",
      "A text field bound both ways to an RxVar[String], with a label, validation, types, and read-only and disabled states.",
      Seq(
        Story("input/basic", "Basic", "Type a name.")(inputBasic),
        Story(
          "input/validation",
          "Validation",
          "Type an address without an @: the field turns invalid."
        )(inputValidation),
        Story("input/types", "Types", "withType sets the input type: password and number here.")(
          inputTypes
        ),
        Story("input/states", "Read-only and disabled", "Press Unlock to enable the second field.")(
          inputStates
        ),
        Story("input/shared", "One value, two fields", "Type in either field.")(inputShared),
        Story.playground(
          "input/props",
          "Props",
          "Change the props above the preview; the code follows.",
          InputProps(),
          Seq(
            Control.text("label", _.label, (p, v) => p.copy(label = v)),
            Control.text("placeholder", _.placeholder, (p, v) => p.copy(placeholder = v)),
            Control.toggle("invalid", _.invalid, (p, v) => p.copy(invalid = v)),
            Control.toggle("disabled", _.disabled, (p, v) => p.copy(disabled = v)),
            Control.toggle("readOnly", _.readOnly, (p, v) => p.copy(readOnly = v))
          )
        )((p: InputProps) => inputProps(p))
      ),
      ApiDoc.of[Input],
      a11yNote = "withLabel renders a <label> tied to the field; withInvalid sets aria-invalid."
    ),
    ComponentPage(
      "textarea",
      "Textarea",
      "A multi-line text field with the same options as Input, plus rows.",
      Seq(
        Story(
          "textarea/counter",
          "Character count",
          "Type more than 140 characters: the field turns invalid."
        )(textareaCounter),
        Story("textarea/read-only", "Read-only", "Select the text: it copies, but doesn't change.")(
          textareaReadOnly
        )
      ),
      ApiDoc.of[Textarea]
    ),
    ComponentPage(
      "code-editor",
      "CodeEditor",
      "A code editor with syntax colors, line numbers, gutter markers, key bindings, and the editing helpers of a code editor.",
      Seq(
        Story(
          "code-editor/sql",
          "SQL",
          "Type ( or ' to see them close, press Mod-/ to comment a line out, Mod-F to find, and Mod-Enter to run."
        )(codeEditorSql),
        Story(
          "code-editor/completion",
          "Completion and hover",
          "Type a dot after users, or press Ctrl-Space (Alt-Esc on macOS); rest the pointer on count or from for docs."
        )(codeEditorCompletion),
        Story(
          "code-editor/languages",
          "Languages",
          "Pick a language: Markdown colors its fenced code with the fence's language."
        )(codeEditorLanguages),
        Story(
          "code-editor/auto-height",
          "Auto height",
          "Press Enter a few times: the editor grows with its text, up to 200 pixels."
        )(codeEditorAutoHeight)
      ),
      ApiDoc.of[CodeEditor],
      a11yNote =
        "The text is a plain <textarea>, so screen readers and IME input work as in any field. Tab indents; press Esc and then Tab to move focus out. F8 and Shift-F8 move to the next and previous marker, the cursor line's marker message is the field's description, and Alt-Enter activates a clickable marker. The completion list keeps focus in the text: aria-activedescendant names the active item, and Up, Down, Enter, Tab, and Esc work while it is open."
    ),
    ComponentPage(
      "tabs",
      "Tabs",
      "TabList and TabPanel over any value, bound to an RxVar, with arrow-key navigation and an onChange that can refuse a switch.",
      Seq(
        Story("tabs/basic", "Basic", "Focus a tab, then press ← →, Home, or End.")(tabsBasic),
        Story(
          "tabs/controlled",
          "Controlled",
          "Press Next and Back: the app sets the RxVar, and the tabs follow."
        )(tabsControlled),
        Story(
          "tabs/guard",
          "Refusing a switch",
          "Try Preview: onChange cancels it until you save."
        )(tabsGuard)
      ),
      ApiDoc.of[TabList[?]] ++ ApiDoc.of[TabPanel[?]] ++ ApiDoc.of[Tab[?]],
      Seq(A11yCheck(wvlet.uni.dom.testing.AriaPattern.Tabs, "[role=tablist]"))
    ),
    ComponentPage(
      "badge",
      "Badge & Kbd",
      "Small labels for counts and status, and key caps for shortcuts.",
      Seq(
        Story("badge/tones", "Tones", "Neutral, accent, danger, and a status dot.")(badgeTones),
        Story("badge/count", "A live count", "Press New message, then Mark all read.")(badgeCount),
        Story("badge/kbd", "Key caps", "Kbd renders <kbd>, for shortcuts in menus and hints.")(
          badgeKbd
        )
      ),
      ApiDoc.of[Badge] ++ ApiDoc.of[Kbd]
    )
  )

end ControlStories
