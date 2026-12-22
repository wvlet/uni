package example.renderer

import example.api.{FolderChoices, FolderList}
import org.scalajs.dom
import wvlet.uni.dom.{DomRef, RxElement}
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Cancelable, Rx, RxVar}
import wvlet.uni.ui.Popover
import wvlet.uni.ui.agent.UiAgent
import wvlet.uni.ui.base.{Align, Fuzzy, Side}

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.language.implicitConversions

/** Paths as the folder picker shows and reads them, with `/` or `\\` between names. */
object FolderPath:
  private def isSeparator(c: Char): Boolean = c == '/' || c == '\\'

  def name(path: String): String = path
    .split("[/\\\\]")
    .filter(_.nonEmpty)
    .lastOption
    .getOrElse(path)

  /** `path` with the home folder as `~`. */
  def short(path: String, home: Option[String]): String =
    home match
      case Some(h) if path == h =>
        "~"
      case Some(h) if path.startsWith(h) && isSeparator(path.charAt(h.length)) =>
        s"~${path.drop(h.length)}"
      case _ =>
        path

  /** [[short]] in about `max` characters. It keeps the end, which tells folders apart. */
  def brief(path: String, home: Option[String], max: Int): String =
    val s = short(path, home)
    if s.length <= max then
      s
    else
      val end = s.takeRight(max)
      s"…${end.drop(math.max(0, end.indexWhere(isSeparator)))}"

  def child(folder: String, name: String): String =
    if folder.lastOption.exists(isSeparator) then
      s"${folder}${name}"
    else
      s"${folder}${separatorOf(folder)}${name}"

  /** `path` with a separator at its end, so what is typed next names a folder in it. */
  def inside(path: String): String = child(path, "")

  private def separatorOf(path: String): String =
    if path.contains('\\') && !path.contains('/') then
      "\\"
    else
      "/"

  /**
    * The folder part and the unfinished name of a typed path, such as `~/work/` and `un`. None for
    * text that is not a path.
    */
  def split(text: String): Option[(String, String)] =
    val t = text.trim
    if t == "~" then
      Some(("~/", ""))
    else if t.startsWith("~/") || t.startsWith("~\\") || t.startsWith("/") ||
      t.startsWith("\\\\") || t.matches("[A-Za-z]:[/\\\\].*")
    then
      Some(t.splitAt(t.lastIndexWhere(isSeparator) + 1))
    else
      None

end FolderPath

/** A folder to choose, under the heading of its group. */
case class FolderRow(path: String, label: String, detail: String, group: String)

/**
  * A popover that chooses a working folder. It lists the recent folders and the ones next to the
  * current folder, and typing filters both. A typed path, the arrow of a row, or the Right key goes
  * into a folder. Hidden from [[UiAgent]], as the Agents view is.
  */
class FolderPicker(
    client: SessionClient,
    current: Rx[Option[String]],
    open: RxVar[Boolean],
    trigger: RxElement,
    onChoose: String => Unit
) extends RxElement:
  import FolderPicker.*

  private val query                         = Rx.variable("")
  private val choices                       = Rx.variable(FolderChoices())
  private val listing                       = Rx.variable(Option.empty[FolderList])
  private val highlighted                   = Rx.variable(0)
  private val error                         = Rx.variable(Option.empty[String])
  private val listId                        = s"folder-picker-${FolderPicker.nextId()}"
  private var currentFolder                 = Option.empty[String]
  private var listed                        = ""
  private var watching: Seq[Cancelable]     = Seq.empty
  private val field: DomRef[dom.html.Input] = DomRef[dom.html.Input]()

  private val rows = Rx.computed(query, choices, listing)(rowsFor)

  override def onMount(node: Any): Unit =
    watching = Seq(
      current.run(f => currentFolder = f),
      open.run { isOpen =>
        if isOpen then
          reset()
      }
    )

  override def beforeUnmount: Unit =
    watching.foreach(_.cancel)
    // Else it opens again with the next mount
    open := false

  private def reset(): Unit =
    listed = ""
    listing := None
    attempt(client.folders())(c => choices := c)
    search("")

  private def search(text: String): Unit =
    query       := text
    highlighted := 0
    error       := None
    val base =
      FolderPath.split(text) match
        case Some((folder, _)) =>
          folder
        case None =>
          currentFolder.fold("~")(f => s"${FolderPath.inside(f)}..")
    if base != listed then
      listed = base
      listing := None
      attempt(client.listFolder(base)) { l =>
        // The user may have typed another path meanwhile
        if listed == base then
          listing := Some(l)
      }

  private def attempt[A](result: Future[A])(f: A => Unit): Unit = result
    .map(f)
    .failed
    .foreach(e => error := Some(Option(e.getMessage).getOrElse(e.toString)))

  /** Show what is inside a folder. */
  private def enter(path: String): Unit =
    search(FolderPath.inside(FolderPath.short(path, choices.get.home)))
    field.current.foreach(_.focus())

  private def choose(path: String): Unit =
    attempt(client.useFolder(path)) {
      case Some(folder) =>
        // First, so what waits for a folder sees it before the popover closes
        onChoose(folder)
        open := false
      case None =>
        error := Some("No such folder")
    }

  private def browse(): Unit =
    attempt(client.browse(currentFolder.getOrElse("~")))(_.foreach(choose))

  private def move(step: Int): Unit =
    val n = rows.get.size
    if n > 0 then
      highlighted.update(i => math.floorMod(i + step, n))
      Option(dom.document.getElementById(rowId(highlighted.get))).foreach(
        _.asInstanceOf[scala.scalajs.js.Dynamic]
          .scrollIntoView(scala.scalajs.js.Dynamic.literal(block = "nearest"))
      )

  private def onKey(e: dom.KeyboardEvent): Unit =
    val row = rows.get.lift(highlighted.get)
    // Enter during IME composition confirms the conversion
    if !e.isComposing then
      e.key match
        case "ArrowDown" =>
          e.preventDefault()
          move(1)
        case "ArrowUp" =>
          e.preventDefault()
          move(-1)
        case "ArrowRight" if row.isDefined && atEnd =>
          e.preventDefault()
          row.foreach(r => enter(r.path))
        case "Enter" =>
          e.preventDefault()
          row
            .map(_.path)
            .orElse(FolderPath.split(query.get).map(_ => query.get.trim))
            .foreach(choose)
        case _ =>
          ()

  private def atEnd: Boolean = field.current.exists(f => f.selectionStart == f.value.length)
  private def rowId(i: Int)  = s"${listId}-${i}"

  private def rowView(row: FolderRow, i: Int): RxElement = div(
    id           -> rowId(i),
    role         -> "option",
    ariaSelected -> highlighted.map(h => (h == i).toString),
    titleAttr    -> row.path,
    cls          ->
      "group flex cursor-pointer items-center gap-2 rounded-md px-2 py-1.5 aria-selected:bg-hover",
    // Keep the focus, and with it the keys, in the text field
    onmousedown -> { (e: dom.MouseEvent) =>
      e.preventDefault()
    },
    onmousemove -> { () =>
      if highlighted.get != i then
        highlighted := i
    },
    onclick -> { () =>
      choose(row.path)
    },
    span(cls -> "text-faint", Icons.folder),
    span(
      cls -> "min-w-0 flex-1",
      span(cls -> "block truncate text-[13px]", row.label),
      when(row.detail.nonEmpty, span(cls -> "block truncate text-[11px] text-faint", row.detail))
    ),
    button(
      tabindex  -> "-1",
      ariaLabel -> s"Look inside ${row.label}",
      titleAttr -> "Look inside  →",
      cls       -> "rounded px-1.5 py-0.5 text-faint hover:bg-raised hover:text-fg",
      onclick   -> { (e: dom.MouseEvent) =>
        e.stopPropagation()
        enter(row.path)
      },
      "›"
    )
  )

  private def heading(group: String, up: Option[String]): RxElement = div(
    role -> "presentation",
    cls  -> "flex items-center px-2 pt-2 pb-1 text-[11px] font-medium text-faint",
    span(cls -> "min-w-0 flex-1 truncate", group),
    up.map(parent =>
      button(
        tabindex    -> "-1",
        cls         -> "rounded px-1.5 py-0.5 hover:bg-hover hover:text-fg",
        onmousedown -> { (e: dom.MouseEvent) =>
          e.preventDefault()
        },
        onclick -> { () =>
          enter(parent)
        },
        "↑ Up"
      )
    )
  )

  private def listView: RxElement = div(
    id        -> listId,
    role      -> "listbox",
    ariaLabel -> "Folders",
    cls       -> "max-h-72 min-h-0 overflow-y-auto",
    Rx.computed(rows, listing, choices) { (all, l, known) =>
        val up   = l.flatMap(_.parent)
        val at   = l.map(x => s"In ${FolderPath.brief(x.folder, known.home, 38)}")
        val list = all
          .zipWithIndex
          .flatMap { (row, i) =>
            val first = i == 0 || all(i - 1).group != row.group
            Option.when(first)(heading(row.group, up.filter(_ => at.contains(row.group)))).toSeq :+
              rowView(row, i)
          }
        // Always there, to go up from an empty folder too
        val rest = at.filterNot(g => all.exists(_.group == g)).map(heading(_, up))
        list ++ rest
      }
      .map(nodes => div(nodes)),
    Rx.computed(rows, listing, error)((all, l, e) => e.orElse(note(all, l)))
      .map(_.fold(span())(t => p(cls -> "px-2 py-3 text-[12px] text-faint", t)))
  )

  private def note(all: Seq[FolderRow], l: Option[FolderList]): Option[String] =
    l match
      case None =>
        Option.when(all.isEmpty)("Reading folders…")
      case Some(FolderList(_, _, _, Some(message))) =>
        Some(message)
      case _ if all.isEmpty =>
        Some("No matching folder")
      case _ if all.size >= maxRows =>
        Some("Keep typing to narrow the list")
      case _ =>
        None

  private def content: RxElement = div(
    cls -> "flex w-80 flex-col gap-1",
    UiAgent.hidden,
    input(
      field.binding,
      cls ->
        "w-full rounded-md border border-line bg-surface px-2.5 py-1.5 text-[13px] outline-none focus:border-brand",
      role                 -> "combobox",
      ariaLabel            -> "Working folder",
      ariaExpanded         -> "true",
      ariaControls         -> listId,
      ariaActivedescendant -> highlighted.map(rowId),
      placeholder          -> "Search, or type a path like ~/work",
      spellcheck           -> false,
      value                -> query,
      oninput              -> { (e: dom.Event) =>
        search(e.target.asInstanceOf[dom.html.Input].value)
      },
      onkeydown -> { (e: dom.KeyboardEvent) =>
        onKey(e)
      }
    ),
    listView,
    div(
      cls -> "flex items-center gap-3 border-t border-line px-2 pt-2 text-[11px] text-faint",
      span(cls -> "flex-1", "↵ choose   → look inside"),
      button(
        cls     -> "rounded px-1.5 py-0.5 font-medium text-muted hover:bg-hover hover:text-fg",
        onclick -> { () =>
          browse()
        },
        "Browse…"
      )
    )
  )

  override def render: RxElement = Popover(open, trigger, content)
    .withSide(Side.Bottom)
    .withAlign(Align.Start)
    .withLabel("Choose a working folder")

end FolderPicker

object FolderPicker:
  private val maxRows = 100
  private var lastId  = 0

  private def nextId(): Int =
    lastId += 1
    lastId

  /**
    * What to list for a text. A path lists its own folder first; other text searches every group.
    */
  def rowsFor(query: String, choices: FolderChoices, listing: Option[FolderList]): Seq[FolderRow] =
    def brief(path: String) = FolderPath.brief(path, choices.home, 38)
    val typed               = FolderPath.split(query)
    val filter              = typed.fold(query.trim)(_._2)
    val inFolder            = listing
      .toSeq
      .flatMap(l =>
        l.names
          // Dot folders are mostly settings, so list them only when asked for
          .filter(n => !n.startsWith(".") || filter.startsWith("."))
          .map(n => FolderRow(FolderPath.child(l.folder, n), n, "", s"In ${brief(l.folder)}"))
      )
    val found =
      if typed.isDefined then
        val itself = listing
          .filter(l => filter.isEmpty && l.error.isEmpty)
          .map(l => FolderRow(l.folder, FolderPath.name(l.folder), brief(l.folder), "This folder"))
        itself.toSeq ++ ranked(filter, inFolder)
      else
        val recent = choices.recent.map(p => FolderRow(p, FolderPath.name(p), brief(p), "Recent"))
        ranked(filter, recent) ++
          ranked(filter, inFolder.filterNot(r => choices.recent.contains(r.path)))
    found.take(maxRows)

  // Best match first, and in the given order for an equal match
  private def ranked(filter: String, rows: Seq[FolderRow]): Seq[FolderRow] =
    if filter.isEmpty then
      rows
    else
      rows
        .flatMap(r => Fuzzy.matches(filter, r.label).map(m => r -> m.score))
        .sortBy((r, score) => (!r.label.equalsIgnoreCase(filter), -score))
        .map(_._1)

end FolderPicker
