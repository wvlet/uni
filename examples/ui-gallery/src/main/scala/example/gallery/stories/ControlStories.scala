package example.gallery.stories

import example.gallery.{A11yCheck, ApiDoc, ComponentPage, Control, Story}
import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.AriaPattern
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

  // #region field/basic
  inline def fieldBasic: RxElement =
    val email = Rx.variable("ada")

    div(
      cls -> "demo-stack demo-narrow",
      Field("Email", Input(email))
        .withDescription("We only use it to sign you in")
        .withError(
          email.map(e => Option.when(e.nonEmpty && !e.contains("@"))("Enter an email address"))
        )
    )
  end fieldBasic
  // #endregion

  // #region field/form
  inline def fieldForm: RxElement =
    val name   = Rx.variable("")
    val region = Rx.variable("Tokyo")
    val plan   = Rx.variable("Free")
    val quota  = Rx.variable(20.0)
    val digest = Rx.variable(true)
    val agreed = Rx.variable(false)
    val saved  = Rx.variable("")

    div(
      cls -> "demo-stack demo-narrow",
      Field("Project name", Input(name)).withDescription("Shown to everyone on the team"),
      Field(
        "Region",
        Select(region, options = Seq("Tokyo", "Oregon", "Frankfurt"), optionLabel = s => s)
      ),
      Field(
        "Plan",
        RadioGroup(plan, options = Seq("Free", "Team", "Enterprise"), optionLabel = s => s)
      ),
      Field("Storage", Slider(quota).withStep(10).withValueText(v => s"${v} GB")).withDescription(
        quota.map(v => s"${v} GB")
      ),
      Switch(digest, label = "Weekly digest"),
      Checkbox(agreed, label = "I agree to the terms"),
      Button("Create project")
        .primary
        .withDisabled(name.join(agreed).map((n, a) => n.isEmpty || !a))
        .onClick(() => saved := s"Created ${name.get} on the ${plan.get} plan"),
      p(cls -> "demo-note", saved)
    )
  end fieldForm
  // #endregion

  // #region checkbox/basic
  inline def checkboxBasic: RxElement =
    val agreed = Rx.variable(false)

    div(
      cls -> "demo-stack",
      Checkbox(agreed, label = "I agree to the terms"),
      Button("Continue").primary.withDisabled(agreed.map(!_))
    )
  end checkboxBasic
  // #endregion

  // #region checkbox/select-all
  inline def checkboxSelectAll: RxElement =
    val files  = Seq("build.sbt", "README.md", "LICENSE")
    val boxes  = files.map(f => f -> Rx.variable(f == "README.md"))
    val picked = Rx.variable(boxes.count(_._2.get))
    val all    = Rx.variable(false)

    // Runs before a box changes, so count the new value instead of the old one
    def onPick(d: ChangeDetails[Any]): Unit =
      picked.update(n =>
        if d.value == true then
          n + 1
        else
          n - 1
      )
      all := picked.get == files.size

    div(
      cls -> "demo-stack",
      Checkbox(all, label = "All files")
        .withMixed(picked.map(n => n > 0 && n < files.size))
        .onChange { d =>
          val on = d.value == true
          boxes.foreach((_, box) => box := on)
          picked := (
            if on then
              files.size
            else
              0
          )
        },
      Separator(),
      boxes.map((file, box) => Checkbox(box, label = file).onChange(onPick)),
      p(cls -> "demo-note", picked.map(n => s"${n} of ${files.size} selected"))
    )
  end checkboxSelectAll
  // #endregion

  // #region checkbox/states
  inline def checkboxStates: RxElement = div(
    cls -> "demo-stack",
    Checkbox(Rx.variable(true), label = "Checked"),
    Checkbox(Rx.variable(false), label = "Mixed").withMixed(Rx.const(true)),
    Checkbox(Rx.variable(false), label = "Invalid").withInvalid(Rx.const(true)),
    Checkbox(Rx.variable(true), label = "Disabled").withDisabled(true)
  )
  // #endregion

  // #region switch/basic
  inline def switchBasic: RxElement =
    val wifi      = Rx.variable(true)
    val bluetooth = Rx.variable(false)

    div(
      cls -> "demo-stack",
      Switch(wifi, label = "Wi-Fi"),
      Switch(bluetooth, label = "Bluetooth"),
      Switch(Rx.variable(false), label = "Not available here").withDisabled(true),
      p(
        cls -> "demo-note",
        wifi.map(on =>
          if on then
            "Wi-Fi is on"
          else
            "Wi-Fi is off"
        )
      )
    )
  end switchBasic
  // #endregion

  // #region switch/guard
  inline def switchGuard: RxElement =
    val beta    = Rx.variable(false)
    val live    = Rx.variable(false)
    val message = Rx.variable("Turn on Beta features first")

    div(
      cls -> "demo-stack",
      Switch(beta, label = "Beta features"),
      Switch(live, label = "Live updates").onChange { d =>
        if !beta.get then
          d.cancel()
          message := "Refused: Beta features is off"
        else
          message := "Accepted"
      },
      p(cls -> "demo-note", message)
    )
  end switchGuard
  // #endregion

  // #region radio-group/basic
  inline def radioGroupBasic: RxElement =
    val plan = Rx.variable("Free")

    div(
      cls -> "demo-stack",
      Field(
        "Plan",
        RadioGroup(plan, options = Seq("Free", "Team", "Enterprise"), optionLabel = s => s)
      ),
      p(cls -> "demo-note", plan.map(p => s"You chose ${p}"))
    )
  end radioGroupBasic
  // #endregion

  // #region radio-group/horizontal
  inline def radioGroupHorizontal: RxElement =
    val size = Rx.variable(Option.empty[String])

    Field(
      "T-shirt size",
      RadioGroup(
        size,
        options = Seq("S", "M", "L", "XL").map(Option(_)),
        optionLabel = _.getOrElse("")
      ).horizontal
    ).withError(size.map(s => Option.when(s.isEmpty)("Choose a size")))
  end radioGroupHorizontal
  // #endregion

  // #region radio-group/guard
  inline def radioGroupGuard: RxElement =
    val seat    = Rx.variable("Aisle")
    val message = Rx.variable("Middle is sold out")

    div(
      cls -> "demo-stack",
      Field(
        "Seat",
        RadioGroup(seat, options = Seq("Aisle", "Middle", "Window"), optionLabel = s => s)
          .onChange { d =>
            if d.value == "Middle" then
              d.cancel()
              message := "Refused: Middle is sold out"
            else
              message := s"You chose ${d.value}"
          }
      ),
      p(cls -> "demo-note", message)
    )
  end radioGroupGuard
  // #endregion

  // #region radio-group/states
  inline def radioGroupStates: RxElement =
    val sizes = Seq("S", "M", "L")

    div(
      cls -> "demo-stack",
      RadioGroup(Rx.variable("M"), options = sizes, optionLabel = s => s)
        .withLabel("Invalid sizes")
        .horizontal
        .withInvalid(Rx.const(true)),
      RadioGroup(Rx.variable("M"), options = sizes, optionLabel = s => s)
        .withLabel("Disabled sizes")
        .horizontal
        .withDisabled(true)
    )
  end radioGroupStates
  // #endregion

  // #region slider/basic
  inline def sliderBasic: RxElement =
    val volume = Rx.variable(40.0)

    div(
      cls -> "demo-stack demo-narrow",
      Field("Volume", Slider(volume).withValueText(v => s"${v}%")),
      p(cls -> "demo-note", volume.map(v => s"${v}%"))
    )
  end sliderBasic
  // #endregion

  // #region slider/steps
  inline def sliderSteps: RxElement =
    val zoom = Rx.variable(1.0)

    div(
      cls -> "demo-stack demo-narrow",
      Slider(zoom)
        .withRange(0.5, 2)
        .withStep(0.25)
        .withLabel("Zoom")
        .withValueText(z => s"${(z * 100).round}%"),
      div(
        style := "height: 90px;",
        span(styleAttr -> zoom.map(z => s"font-size: ${z * 24}px;"), "Aa")
      ),
      Button("Reset").ghost.small.onClick(() => zoom := 1.0)
    )
  end sliderSteps
  // #endregion

  // #region slider/guard
  inline def sliderGuard: RxElement =
    val budget = Rx.variable(40.0)

    div(
      cls -> "demo-stack demo-narrow",
      Field(
        "Budget",
        Slider(budget)
          .withValueText(v => s"${v} dollars")
          .onChange { d =>
            d.value match
              case v: Double if v > 80 =>
                d.cancel()
              case _ =>
          }
      ),
      p(cls -> "demo-note", budget.map(v => s"${v} dollars of at most 80"))
    )
  end sliderGuard
  // #endregion

  // #region slider/states
  inline def sliderStates: RxElement = div(
    cls -> "demo-stack demo-narrow",
    Slider(Rx.variable(60.0)).withLabel("Invalid").withInvalid(Rx.const(true)),
    Slider(Rx.variable(60.0)).withLabel("Disabled").withDisabled(true)
  )
  // #endregion

  // #region number-input/basic
  inline def numberInputBasic: RxElement =
    val replicas = Rx.variable(3.0)

    div(
      cls -> "demo-stack",
      Field("Replicas", NumberInput(replicas).withRange(1, 20)).withDescription("From 1 to 20"),
      p(cls -> "demo-note", replicas.map(n => s"Running ${n} replicas"))
    )
  end numberInputBasic
  // #endregion

  // #region number-input/steps
  inline def numberInputSteps: RxElement =
    val price  = Rx.variable(19.9)
    val memory = Rx.variable(2.5)

    div(
      cls -> "demo-stack",
      Field("Price", NumberInput(price).withMin(0).withStep(0.1).withDecimals(2)),
      Field("Memory", NumberInput(memory).withRange(0.5, 64).withStep(0.5).withUnit("GB")),
      p(cls -> "demo-note", Rx.join(price, memory).map((p, m) => s"${p} for ${m} GB"))
    )
  end numberInputSteps
  // #endregion

  // #region number-input/optional
  inline def numberInputOptional: RxElement =
    val limit = Rx.variable(Option.empty[Double])

    div(
      cls -> "demo-stack",
      Field("Row limit", NumberInput.optional(limit).withMin(1).withPlaceholder("No limit")),
      p(cls -> "demo-note", limit.map(_.fold("Returns every row")(n => s"Returns ${n} rows")))
    )
  end numberInputOptional
  // #endregion

  // #region number-input/states
  inline def numberInputStates: RxElement =
    val even = Rx.variable(4.0)

    div(
      cls -> "demo-stack",
      Field(
        "Even numbers only",
        NumberInput(even).onChange { d =>
          d.value match
            case n: Double if n % 2 != 0 =>
              d.cancel()
            case _ =>
        }
      ),
      NumberInput(Rx.variable(7.0)).withLabel("Invalid").withInvalid(Rx.const(true)),
      NumberInput(Rx.variable(7.0)).withLabel("Disabled").withDisabled(true)
    )
  end numberInputStates
  // #endregion

  // Every time zone the browser knows
  val timeZones: Seq[String] =
    scala
      .scalajs
      .js
      .Dynamic
      .global
      .Intl
      .supportedValuesOf("timeZone")
      .asInstanceOf[scala.scalajs.js.Array[String]]
      .toSeq

  // #region combobox/basic
  inline def comboboxBasic: RxElement =
    val zone = Rx.variable(Option("Asia/Tokyo"))

    div(
      cls -> "demo-stack demo-narrow",
      Field(
        "Time zone",
        Combobox(zone, options = timeZones, optionLabel = z => z.replace("_", " ")).withPlaceholder(
          "Search time zones"
        )
      ),
      p(cls -> "demo-note", zone.map(_.fold("Nothing chosen")(z => s"You chose ${z}")))
    )
  end comboboxBasic
  // #endregion

  // #region combobox/search
  inline def comboboxSearch: RxElement =
    val people = Seq("Ada Lovelace", "Alan Turing", "Barbara Liskov", "Grace Hopper", "Jim Gray")
    val owner  = Rx.variable(Option.empty[String])
    // Stands in for a call to a server
    def findPeople(text: String): Rx[Seq[String]] = Rx
      .delay(600, java.util.concurrent.TimeUnit.MILLISECONDS)
      .map(_ => people.filter(_.toLowerCase.contains(text.toLowerCase)))

    div(
      cls -> "demo-stack demo-narrow",
      Field(
        "Owner",
        Combobox
          .search(owner, optionLabel = (name: String) => name)(text => findPeople(text))
          .withPlaceholder("Search people")
      ),
      p(cls -> "demo-note", owner.map(_.fold("No owner")(o => s"Owned by ${o}")))
    )
  end comboboxSearch
  // #endregion

  // #region combobox/failure
  inline def comboboxFailure: RxElement =
    val table = Rx.variable(Option.empty[String])
    val up    = Rx.variable(false)

    div(
      cls -> "demo-stack demo-narrow",
      Switch(up, label = "Server is up"),
      Combobox
        .search(table, optionLabel = (t: String) => t) { text =>
          if up.get then
            Rx.const(Seq("customers", "orders", "products").filter(_.contains(text)))
          else
            Rx.exception(Exception("offline"))
        }
        .withLabel("Table")
        .withPlaceholder("Search tables")
        .withFailedText(e => s"The server is ${e.getMessage}. Press Enter to try again")
    )
  end comboboxFailure
  // #endregion

  // #region combobox/states
  inline def comboboxStates: RxElement =
    val sizes = Seq("Small", "Medium", "Large")

    div(
      cls -> "demo-stack demo-narrow",
      Combobox(Rx.variable(Option("Medium")), options = sizes, optionLabel = s => s)
        .withLabel("Large is refused")
        .onChange { d =>
          if d.value == Some("Large") then
            d.cancel()
        },
      Combobox(Rx.variable(Option("Medium")), options = sizes, optionLabel = s => s)
        .withLabel("Invalid")
        .withInvalid(Rx.const(true)),
      Combobox(Rx.variable(Option("Medium")), options = sizes, optionLabel = s => s)
        .withLabel("Disabled")
        .withDisabled(true)
    )
  end comboboxStates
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

  // #region code-editor/folding
  inline def codeEditorFolding: RxElement =
    val source = Rx.variable("""type Order = { id: number; total: number };
        |
        |const queries = {
        |  daily: {
        |    // A bracket in a comment starts no block: {
        |    sql: `select date, sum(total)
        |          from orders
        |          group by date`,
        |    retries: 3,
        |  },
        |  largest: {
        |    sql: "select * from orders order by total desc limit 10",
        |  },
        |};
        |
        |export function summary(orders: Order[]): Map<string, number> {
        |  const totals = new Map<string, number>();
        |  for (const order of orders) {
        |    const size = order.total > 1000 ? "large" : "small";
        |    totals.set(size, (totals.get(size) ?? 0) + order.total);
        |  }
        |  return totals;
        |}""".stripMargin)
    val editor = CodeEditor(source)
      .withLanguage(wvlet.uni.text.syntax.Language.typescript)
      .withLabel("TypeScript source")
      .withLineNumbers()
      .withReadOnly(true)
      .withFolding()

    div(
      cls -> "demo-stack",
      div(
        cls -> "demo-row",
        Button("Fold all").onClick(() => editor.foldAll()),
        Button("Unfold all").onClick(() => editor.unfoldAll())
      ),
      div(style := "height: 360px;", editor)
    )
  end codeEditorFolding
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
      "field",
      "Field",
      "A visible label, a description, and an error message, connected to the one control they are for.",
      Seq(
        Story(
          "field/basic",
          "Label, hint, and error",
          "Add an @ to clear the error; clear the field to see it without one."
        )(fieldBasic),
        Story("field/form", "A whole form", "Fill in a name and agree to enable the button.")(
          fieldForm
        )
      ),
      ApiDoc.of[Field],
      a11yNote =
        "The label names the control (<label for>, or aria-labelledby for a group), aria-describedby points to the description and the error, and an error sets aria-invalid."
    ),
    ComponentPage(
      "checkbox",
      "Checkbox",
      "A box people tick, bound to an RxVar[Boolean], with a mixed state for a box that stands for several others.",
      Seq(
        Story("checkbox/basic", "Basic", "Tick the box, or click its label.")(checkboxBasic),
        Story(
          "checkbox/select-all",
          "Select all",
          "The first box shows a dash while only some files are selected."
        )(checkboxSelectAll),
        Story("checkbox/states", "States", "Checked, mixed, invalid, and disabled.")(checkboxStates)
      ),
      ApiDoc.of[Checkbox],
      a11yNote = "A native checkbox inside its <label>. Space changes it."
    ),
    ComponentPage(
      "switch",
      "Switch",
      "An on/off setting that applies at once, bound to an RxVar[Boolean].",
      Seq(
        Story("switch/basic", "Basic", "Click a switch, or focus it and press Space.")(switchBasic),
        Story(
          "switch/guard",
          "Refuse a change",
          "Turn on Live updates before and after Beta features."
        )(switchGuard)
      ),
      ApiDoc.of[Switch],
      a11yNote = "A native checkbox with role=switch inside its <label>. Space changes it."
    ),
    ComponentPage(
      "radio-group",
      "RadioGroup",
      "One choice among a few options that are all in view.",
      Seq(
        Story("radio-group/basic", "Basic", "Click an option, or use the arrow keys.")(
          radioGroupBasic
        ),
        Story(
          "radio-group/horizontal",
          "Side by side, nothing chosen",
          "An RxVar[Option[A]] starts with no option checked."
        )(radioGroupHorizontal),
        Story("radio-group/guard", "Refuse a choice", "Choose Middle: the group keeps your seat.")(
          radioGroupGuard
        ),
        Story("radio-group/states", "Invalid and disabled", "Red borders, and a faded group.")(
          radioGroupStates
        )
      ),
      ApiDoc.of[RadioGroup[?]],
      Seq(A11yCheck(AriaPattern.RadioGroup, "[role=radiogroup]"))
    ),
    ComponentPage(
      "slider",
      "Slider",
      "A number between a minimum and a maximum, set by dragging or with the arrow keys.",
      Seq(
        Story("slider/basic", "Basic", "Drag the handle, or focus it and use the arrow keys.")(
          sliderBasic
        ),
        Story("slider/steps", "Range and steps", "From 50% to 200% in steps of 25%.")(sliderSteps),
        Story("slider/guard", "Refuse a change", "Drag past 80: the handle stops there.")(
          sliderGuard
        ),
        Story("slider/states", "Invalid and disabled", "A red slider, and a faded one.")(
          sliderStates
        )
      ),
      ApiDoc.of[Slider],
      Seq(A11yCheck(AriaPattern.Slider, ".uni-slider"))
    ),
    ComponentPage(
      "number-input",
      "NumberInput",
      "A field for an exact number, with a range, a step, and buttons.",
      Seq(
        Story(
          "number-input/basic",
          "Basic",
          "Type a number, use the arrow keys, or hold a button."
        )(numberInputBasic),
        Story("number-input/steps", "Steps, decimals, and a unit", "Shift+Up moves ten steps.")(
          numberInputSteps
        ),
        Story("number-input/optional", "Optional", "An empty field means None.")(
          numberInputOptional
        ),
        Story(
          "number-input/states",
          "Refused, invalid, and disabled",
          "Type 5 in the first field."
        )(numberInputStates)
      ),
      ApiDoc.of[NumberInput],
      Seq(A11yCheck(AriaPattern.SpinButton, "[role=spinbutton]"))
    ),
    ComponentPage(
      "combobox",
      "Combobox",
      "A text field that searches a long list of options, or a server, and holds the chosen one.",
      Seq(
        Story("combobox/basic", "Basic", "Type part of a city, such as york.")(comboboxBasic),
        Story("combobox/search", "Search a server", "Each search takes 0.6 seconds.")(
          comboboxSearch
        ),
        Story("combobox/failure", "A failed search", "Open it, then turn the server on.")(
          comboboxFailure
        ),
        Story("combobox/states", "Refused, invalid, and disabled", "Choose Large in the first.")(
          comboboxStates
        )
      ),
      ApiDoc.of[Combobox[?]],
      Seq(
        A11yCheck(
          AriaPattern.Combobox,
          "[role=combobox][aria-expanded=true]",
          "Open a list: the check runs as it opens."
        )
      )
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
          "code-editor/folding",
          "Folding",
          "Click an arrow in the gutter to close a block, and the ⋯ badge to open it. ⌥⌘[ on macOS, or Ctrl-Shift-[ elsewhere, closes the block at the cursor."
        )(codeEditorFolding),
        Story(
          "code-editor/auto-height",
          "Auto height",
          "Press Enter a few times: the editor grows with its text, up to 200 pixels."
        )(codeEditorAutoHeight)
      ),
      ApiDoc.of[CodeEditor],
      a11yNote =
        "The text is a plain <textarea>, so screen readers and IME input work as in any field. Tab indents; press Esc and then Tab to move focus out. F8 and Shift-F8 move to the next and previous marker, the cursor line's marker message is the field's description, and Alt-Enter activates a clickable marker. In a read-only editor with folding, ⌥⌘[ and ⌥⌘] (Ctrl-Shift-[ and Ctrl-Shift-] elsewhere) close and open the block at the cursor, and the description tells how many lines are hidden. The completion list keeps focus in the text: aria-activedescendant names the active item, and Up, Down, Enter, Tab, and Esc work while it is open."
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
