/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.ui.agent

import org.scalajs.dom
import wvlet.uni.dom.{DomNode, DomRenderer, Windows}
import wvlet.uni.dom.all.data
import wvlet.uni.json.JSON.{JSONArray, JSONLong, JSONObject}
import wvlet.uni.ai.mcp.MCPServer
import wvlet.uni.rx.{Cancelable, OnCompletion, OnFailure, OnNext, Rx, RxRunner}
import wvlet.uni.ui.{AlertDialog, ChangeSource}

import scala.collection.mutable
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.util.control.NonFatal

/** What an agent asks to do: run `action` on the component `ref` of `kind`. */
case class AgentTarget(ref: String, kind: String, action: String)

/**
  * What an agent may do once [[UiAgent.install]] runs. Snapshots list only the actions the policy
  * allows. Components marked [[UiAgent.hidden]] never appear, and actions on components marked
  * [[UiAgent.confirm]] wait for the human's answer.
  *
  * {{{
  *   UiAgent.install(AgentPolicy.allowAll)                            // the default
  *   UiAgent.install(AgentPolicy.readOnly)                            // snapshots only
  *   UiAgent.install(AgentPolicy.allow(t => t.kind != "button"))      // no presses
  * }}}
  *
  * @param confirm
  *   asks the human about an action marked [[UiAgent.confirm]]; the default shows an
  *   [[AlertDialog]]
  */
class AgentPolicy(val allows: AgentTarget => Boolean, val confirm: String => Rx[Boolean]):
  def withAllows(f: AgentTarget => Boolean): AgentPolicy = AgentPolicy(f, confirm)

  /** Replaces the confirmation dialog, such as with a fixed answer in tests. */
  def withConfirm(f: String => Rx[Boolean]): AgentPolicy = AgentPolicy(allows, f)

object AgentPolicy:
  val allowAll: AgentPolicy = AgentPolicy(_ => true, UiAgent.confirmWithDialog)
  val readOnly: AgentPolicy = AgentPolicy(_ => false, UiAgent.confirmWithDialog)

  def allow(f: AgentTarget => Boolean): AgentPolicy = AgentPolicy(f, UiAgent.confirmWithDialog)

/**
  * Lets an AI agent read and operate the uni-ui components on screen. Off until the app installs
  * it:
  *
  * {{{
  *   val agent = UiAgent.install()
  *   agent.snapshot()                         // the components, their values, and actions
  *   agent.act("select:region", "select", Some("Tokyo"))
  *   agent.changes(since = 0)                 // what the human changed meanwhile
  * }}}
  *
  * Every change an agent makes goes through the component's `onChange` handler with
  * `ChangeSource.Agent`, so the app can refuse it. [[api]] is the same API as JSON for transports:
  * [[installWebMcp]] registers it as WebMCP tools, and `MCPServer.withTools[UiAgentApi]` serves it
  * as MCP tools.
  *
  * @param root
  *   the element whose components the agent sees; overlays render into `document.body`, so the
  *   default is the body. A Dock under it also shows the panels detached into windows of their own,
  *   inside the Dock's node.
  */
class UiAgent private (val policy: AgentPolicy, root: () => dom.Element):

  private val bufferSize               = 500
  private val buffer                   = mutable.ArrayDeque.empty[UiChange]
  private var subscription: Cancelable = AgentRegistry.subscribe { c =>
    if c.source != ChangeSource.Agent then
      buffer.append(c)
      if buffer.size > bufferSize then
        buffer.removeHead()
  }

  /** The components on screen, as trees that follow the page's nesting. */
  def snapshot(): Seq[UiNode] =
    val out = mutable.ArrayBuffer.empty[UiNode]
    collect(root(), out)
    out.toSeq

  private def collect(el: dom.Element, out: mutable.ArrayBuffer[UiNode]): Unit =
    if !AgentDom.hidesSubtree(el) then
      def children(into: mutable.ArrayBuffer[UiNode]): Unit =
        var c = el.firstElementChild
        while c != null do
          collect(c, into)
          c = c.nextElementSibling
      AgentRegistry.entryOf(el) match
        case Some(e) =>
          val kids = mutable.ArrayBuffer.empty[UiNode]
          children(kids)
          // Components in the component's other windows, after those on the page
          e.binding.windows.foreach(collect(_, kids))
          out += nodeOf(e, kids.toSeq)
        case None =>
          children(out)

  private val maxItems = AgentAction.maxChoices

  private def nodeOf(e: AgentRegistry.Entry, children: Seq[UiNode]): UiNode =
    val b        = e.binding
    val ref      = AgentRegistry.refOf(e)
    val disabled = b.disabled
    val readOnly = b.readOnly
    val items    = b.items
    val actions  =
      if disabled || readOnly then
        Nil
      else
        b.actions
          .filter(a => policy.allows(AgentTarget(ref, b.kind, a.name)))
          .map(a => UiAction(a.name, a.description, a.input))
    UiNode(
      ref = ref,
      kind = b.kind,
      label = AgentRegistry.nameOf(e),
      value =
        if AgentDom.isSecret(e.element) then
          b.value.map(_ => AgentDom.Redacted)
        else
          b.value
      ,
      items = items.take(maxItems),
      moreItems = math.max(0, items.size - maxItems),
      disabled = disabled,
      readOnly = readOnly,
      actions = actions,
      children = children
    )

  end nodeOf

  /**
    * The components matching every given filter, flattened: `kind`, text in the label or value
    * (case-insensitive), and a ref prefix.
    */
  def query(
      kind: Option[String] = None,
      text: Option[String] = None,
      ref: Option[String] = None
  ): Seq[UiNode] =
    val t = text.map(_.toLowerCase)
    snapshot()
      .flatMap(_.flatten)
      .filter { n =>
        kind.forall(_ == n.kind) && ref.forall(n.ref.startsWith) &&
        t.forall(s => n.label.toLowerCase.contains(s) || n.value.exists(_.toLowerCase.contains(s)))
      }
      .map(_.copy(children = Nil))

  // Only the entries a snapshot lists, so hidden or shadowed ones never claim or match a ref
  private def find(ref: String): Option[(AgentRegistry.Entry, UiNode)] =
    val listed = AgentRegistry
      .all
      .filter(e => AgentRegistry.entryOf(e.element).contains(e) && !AgentDom.isHidden(e.element))
    // The root, and the other windows of the components under it, as a snapshot walks them
    val top   = root()
    val roots = top +: listed.filter(e => top.contains(e.element)).flatMap(_.binding.windows)
    listed
      .filter(e => roots.exists(_.contains(e.element)))
      .find(e => AgentRegistry.refOf(e) == ref)
      .map(e => (e, nodeOf(e, Nil)))

  /**
    * Runs `action` on the component `ref`, as an agent. The result comes once the change is made,
    * refused, or, for a component marked [[UiAgent.confirm]], once the human answers.
    */
  // The confirmation this agent waits on, if any
  private var pending: Cancelable = Cancelable.empty

  def act(ref: String, action: String, value: Option[String] = None): Rx[ActResult] =
    find(ref) match
      case _ if UiAgent.confirming =>
        // Nothing runs while the human decides, so an agent cannot press the dialog's own buttons
        Rx.const(ActResult(ActStatus.Refused, "An action is waiting for the human's answer"))
      case None =>
        Rx.const(ActResult(ActStatus.NotFound, s"No component '${ref}' on screen"))
      case Some((e, node)) =>
        e.binding.actions.find(_.name == action) match
          case None =>
            Rx.const(ActResult(ActStatus.Refused, s"'${ref}' has no action '${action}'"))
          case Some(_) if node.disabled =>
            Rx.const(ActResult(ActStatus.Refused, s"'${ref}' is disabled"))
          case Some(_) if node.readOnly =>
            Rx.const(ActResult(ActStatus.Refused, s"'${ref}' is read-only"))
          case Some(_) if node.action(action).isEmpty =>
            Rx.const(ActResult(ActStatus.Refused, s"The policy does not allow '${action}'"))
          case Some(a) =>
            AgentDom.confirmation(e.element).orElse(a.confirm(value)) match
              case None =>
                finish(ref, a, run(ref, a, value))
              case Some(message) =>
                // The question shows in the main window, so bring it up from a detached panel's
                if e.element.ownerDocument ne dom.document then
                  Windows.raisePage(): Unit
                confirmThenRun(message, ref, a, value).flatMap(finish(ref, a, _))

  // Waits for an action that takes time, such as a search, and reports the component as it is then
  private def finish(ref: String, a: AgentAction, r: ActResult): Rx[ActResult] =
    a.result match
      case Some(done) if r.status == ActStatus.Applied =>
        done().map { failure =>
          ActResult(
            if failure.isDefined then
              ActStatus.Refused
            else
              ActStatus.Applied
            ,
            failure.getOrElse(""),
            find(ref).map(_._2)
          )
        }
      case _ =>
        Rx.const(r)

  private def confirmThenRun(
      message: String,
      ref: String,
      a: AgentAction,
      value: Option[String]
  ): Rx[ActResult] =
    val result = Rx.variable(Option.empty[ActResult])
    var answer = Cancelable.empty
    // Every way the question ends releases the lock, so a lost answer can't block later actions
    def settle(r: => ActResult): Unit =
      if result.get.isEmpty then
        UiAgent.confirming = false
        pending = Cancelable.empty
        result := Some(r)
        answer.cancel
    UiAgent.confirming = true
    pending = Cancelable(() => settle(ActResult(ActStatus.Declined, "The agent was uninstalled")))
    try
      answer =
        RxRunner.run(policy.confirm(message)) {
          case OnNext(ok) =>
            settle(
              if ok == true then
                run(ref, a, value)
              else
                ActResult(ActStatus.Declined, "The human declined")
            )
          case OnFailure(err) =>
            settle(ActResult(ActStatus.Declined, s"Confirmation failed: ${err.getMessage}"))
          case _ =>
            settle(ActResult(ActStatus.Declined, "The confirmation ended without an answer"))
        }
    catch
      case NonFatal(err) =>
        settle(ActResult(ActStatus.Declined, s"Confirmation failed: ${err.getMessage}"))
    result.filter(_.isDefined).map(_.get)

  end confirmThenRun

  private def run(ref: String, a: AgentAction, value: Option[String]): ActResult =
    try
      val changes = AgentRegistry.tracking {
        ChangeSource.withSource(ChangeSource.Agent)(a.run(value))
      }
      val after = find(ref).map(_._2)
      if changes.exists(_.canceled) then
        ActResult(ActStatus.Canceled, "The app canceled the change", after)
      else
        ActResult(ActStatus.Applied, "", after)
    catch
      case err: AgentInputError =>
        ActResult(ActStatus.Refused, err.getMessage)

  /**
    * Changes made by people and app code (not by agents) after the cursor `since`, oldest first,
    * with the cursor to pass next time. Keeps the latest 500.
    */
  def changes(since: Long = 0): (Seq[UiChange], Long) =
    val xs = buffer.filter(_.seq > since).toSeq
    (xs, xs.lastOption.map(_.seq).getOrElse(math.max(since, buffer.lastOption.fold(0L)(_.seq))))

  /** Calls `f` with every change components make to app state, including the agent's own. */
  def subscribe(f: UiChange => Unit): Cancelable = AgentRegistry.subscribe(f)

  /** This agent as [[UiAgentApi]], whose results are JSON text, for MCP and other transports. */
  lazy val api: UiAgentApi =
    new UiAgentApi:
      private def list(xs: Seq[UiNode]): String = JSONArray(xs.map(_.toJSON).toIndexedSeq).toJSON

      override def snapshot(): Rx[String] = Rx.single(list(UiAgent.this.snapshot()))

      override def query(
          kind: Option[String],
          text: Option[String],
          ref: Option[String]
      ): Rx[String] = Rx.single(list(UiAgent.this.query(kind, text, ref)))

      override def act(ref: String, action: String, value: Option[String]): Rx[String] =
        UiAgent.this.act(ref, action, value).map(_.toJSON.toJSON)

      override def changes(since: Long): Rx[String] =
        val (xs, cursor) = UiAgent.this.changes(since)
        Rx.single(
          JSONObject(
            Seq("changes" -> JSONArray(xs.map(_.toJSON).toIndexedSeq), "cursor" -> JSONLong(cursor))
          ).toJSON
        )

  /**
    * Registers [[api]] as WebMCP tools when the browser offers `document.modelContext`, so an agent
    * in the browser can call them. Does nothing elsewhere. Cancel the result to unregister them.
    *
    * The browser adds the tools a moment later. Wait for [[WebMcpRegistration.registered]] before
    * code that expects them, such as a call to `getTools()`.
    */
  def installWebMcp(): WebMcpRegistration =
    val mc = dom.document.asInstanceOf[js.Dynamic].selectDynamic("modelContext")
    if js.isUndefined(mc) || mc == null then
      WebMcpRegistration(Future.successful(Nil), () => ())
    else
      val server      = MCPServer().withName("uni-ui").withTools[UiAgentApi](api)
      val controller  = dom.AbortController()
      val registering = server
        .tools
        .map { t =>
          val execute: js.Function1[js.Any, js.Promise[js.Any]] =
            args => UiAgent.callTool(server, t.name, args)
          val tool = js
            .Dynamic
            .literal(
              name = t.name,
              description = t.description.getOrElse(""),
              inputSchema = js.JSON.parse(t.inputSchema.toJSON),
              execute = execute,
              annotations = js.JSON.parse(t.hints.fold("{}")(_.toJSON.toJSON))
            )
          def failed(err: Any): Option[String] =
            // Canceling before the browser added the tool rejects its promise too
            if !controller.signal.aborted then
              dom.console.warn(s"WebMCP registerTool(${t.name}) failed: ${err}")
            None
          // Chrome reports a failed registration (e.g., a duplicate name) by rejecting the promise
          // registerTool returns
          try
            val registered = mc.registerTool(tool, js.Dynamic.literal(signal = controller.signal))
            js.Dynamic
              .global
              .Promise
              .resolve(registered)
              .asInstanceOf[js.Promise[js.Any]]
              .toFuture
              .map(_ => Option(t.name))
              .recover { case NonFatal(e) =>
                failed(e.getMessage)
              }
          catch
            case e: js.JavaScriptException =>
              Future.successful(failed(e.exception))
        }
      WebMcpRegistration(Future.sequence(registering).map(_.flatten), () => controller.abort())
    end if

  end installWebMcp

  /** Stops recording changes. Components stay registered for other agents. */
  def uninstall(): Unit =
    subscription.cancel
    subscription = Cancelable.empty
    pending.cancel
    buffer.clear()

end UiAgent

/** The WebMCP tools of [[UiAgent.installWebMcp]]. Cancel it to unregister them. */
class WebMcpRegistration private[agent] (tools: Future[Seq[String]], unregister: () => Unit)
    extends Cancelable:
  /**
    * Emits the names of the registered tools once the browser has answered for every tool. A tool
    * it refused is left out, with a warning in the console. Empty where there is no WebMCP.
    */
  val registered: Rx[Seq[String]] = Rx.future(tools)

  override def cancel: Unit = unregister()

object UiAgent:
  private[agent] val RefAttr     = "data-agent-ref"
  private[agent] val HiddenAttr  = "data-agent-hidden"
  private[agent] val SecretAttr  = "data-agent-secret"
  private[agent] val ConfirmAttr = "data-agent-confirm"

  // True while a confirmation dialog waits, so an agent cannot act again (or answer the dialog)
  private[agent] var confirming = false

  /**
    * Lets an agent see and operate the components under `root` (the body by default). See
    * [[AgentPolicy]] for what it may do.
    */
  def install(
      policy: AgentPolicy = AgentPolicy.allowAll,
      root: => dom.Element = dom.document.body
  ): UiAgent = UiAgent(policy, () => root)

  /** A stable ref for this component, such as `UiAgent.ref("region")`. */
  def ref(name: String): DomNode = data("agent-ref") -> name

  /** Hides this element and everything inside it from agents. */
  def hidden: DomNode = data("agent-hidden") -> "true"

  /** Agents see this component, but its value reads `<redacted>`. Password fields always do. */
  def secret: DomNode = data("agent-secret") -> "true"

  /** An agent's actions on this component, or inside it, wait for the human to allow them. */
  def confirm(message: String): DomNode = data("agent-confirm") -> message

  /** Asks the human with an [[AlertDialog]] whether the agent may go ahead. */
  def confirmWithDialog(message: String): Rx[Boolean] =
    val open   = Rx.variable(true)
    val answer = Rx.variable(Option.empty[Boolean])
    val host   = dom.document.createElement("div")
    host.setAttribute(HiddenAttr, "true")
    dom.document.body.appendChild(host)
    var rendered                  = Cancelable.empty
    def finish(ok: Boolean): Unit =
      answer := Some(ok)
      // After the dialog's own click handling is done
      dom
        .window
        .setTimeout(
          () =>
            rendered.cancel
            host.remove()
          ,
          0
        )
    rendered = DomRenderer.renderTo(
      host,
      AlertDialog(open, title = message)
        .withDescription("An AI agent asked to do this.")
        .withConfirmLabel("Allow")
        .withCancelLabel("Deny")
        .onConfirm(() => finish(true))
        .onCancel(() => finish(false))
    )
    answer.filter(_.isDefined).map(_.get)

  end confirmWithDialog

  /**
    * The text of an MCP tool result, which WebMCP passes to the agent as-is. Returning the result
    * object instead would make the browser JSON-encode it, double-encoding a snapshot's JSON. A
    * tool error (`isError`) resolves with its message too, since the browser replaces a rejection's
    * message with a generic one.
    */
  private def toolText(result: js.Dynamic): String =
    val content = result.selectDynamic("content")
    if js.Array.isArray(content) then
      content
        .asInstanceOf[js.Array[js.Dynamic]]
        .filter(c => js.typeOf(c.selectDynamic("text")) == "string")
        .map(_.selectDynamic("text").toString)
        .mkString("\n")
    else
      js.JSON.stringify(result)

  /** Calls the MCP tool `name` of `server`, resolving with the text of its result. */
  private def callTool(server: MCPServer, name: String, args: js.Any): js.Promise[js.Any] =
    val params = js.Dynamic.literal(name = name, arguments = Option(args).getOrElse(js.Object()))
    val line   = js
      .JSON
      .stringify(
        js.Dynamic.literal(jsonrpc = "2.0", id = 1, method = "tools/call", params = params)
      )
    js.Promise[js.Any] { (resolve, reject) =>
      RxRunner.run(server.handleMessage(line)) {
        case OnNext(v) =>
          val response = js.JSON.parse(v.asInstanceOf[Option[String]].getOrElse("{}"))
          val result   = response.selectDynamic("result")
          if js.isUndefined(result) then
            reject(js.JavaScriptException(response.selectDynamic("error")))
          else
            resolve(toolText(result))
        case OnFailure(e) =>
          reject(e)
        case _ =>
      }
    }

end UiAgent
