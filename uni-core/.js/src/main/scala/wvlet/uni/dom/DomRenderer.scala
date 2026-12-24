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
package wvlet.uni.dom

import org.scalajs.dom
import org.scalajs.dom.{MutationObserver, MutationObserverInit}
import wvlet.uni.rx.{
  Cancelable,
  OnCompletion,
  OnError,
  OnFailure,
  OnNext,
  Rx,
  RxOps,
  RxRunner,
  RxVar
}
import wvlet.uni.log.LogSupport

import scala.scalajs.js
import scala.util.{Failure, Success, Try}

/**
  * Renders DomNodes to the browser DOM.
  *
  * This renderer composes Cancelable objects to properly clean up resources (event listeners, Rx
  * subscriptions) when elements are removed from the DOM.
  */
object DomRenderer extends LogSupport:

  /**
    * Render a DomNode to a div element with the given id. If the node doesn't exist, creates a new
    * div element with the nodeId.
    *
    * @param nodeId
    *   The id of the target element
    * @param domNode
    *   The node to render
    * @return
    *   A pair of the rendered DOM node and a Cancelable for cleanup
    */
  def renderToNode(nodeId: String, domNode: DomNode): (dom.Node, Cancelable) =
    val node =
      dom.document.getElementById(nodeId) match
        case null =>
          val elem = dom.document.createElement("div")
          elem.setAttribute("id", nodeId)
          dom.document.body.appendChild(elem)
        case other =>
          other
    (node, renderTo(node, domNode))

  /**
    * Convert a DOM node to its HTML string representation.
    */
  def renderToHtml(node: dom.Node): String =
    node match
      case AnyRealm.Element(e) =>
        e.outerHTML
      case _ =>
        node.innerText

  /**
    * Resolve the effective namespace for an element based on its own namespace and parent context.
    *
    * Rules:
    *   - SVG element always uses SVG namespace
    *   - Children of foreignObject use XHTML namespace
    *   - Elements with default XHTML namespace inherit SVG namespace from SVG parent
    *   - Elements with explicit non-XHTML namespace use their own namespace
    */
  private def resolveNamespace(
      elem: DomElement,
      parentName: String,
      parentNs: DomNamespace
  ): DomNamespace =
    elem.name match
      case "svg" =>
        // SVG element always uses SVG namespace
        DomNamespace.svg
      case _ if parentName == "foreignobject" =>
        // Children of foreignObject use XHTML namespace (lowercased to match getNodeName)
        DomNamespace.xhtml
      case _ if elem.namespace == DomNamespace.xhtml && parentNs == DomNamespace.svg =>
        // Inherit SVG namespace from parent
        DomNamespace.svg
      case _ =>
        elem.namespace

  private def createDomNode(
      e: DomElement,
      parentName: String = "",
      parentNs: DomNamespace = DomNamespace.xhtml,
      doc: dom.Document = dom.document
  ): dom.Node =
    val ns   = resolveNamespace(e, parentName, parentNs)
    val elem =
      ns match
        case DomNamespace.xhtml =>
          dom.document.createElement(e.name)
        case _ =>
          dom.document.createElementNS(ns.uri, e.name)
    // Its modifiers run before it is mounted, so give it the document of the window it goes into
    // now. Adopting it, rather than creating it with `doc`, keeps it an instance of this window's
    // classes, so an app's `case e: dom.HTMLElement` still matches.
    if doc ne dom.document then
      doc.adoptNode(elem)
    elem

  /**
    * Create a new DOM node from the given RxElement.
    *
    * @return
    *   A pair of the rendered DOM node and a Cancelable for cleanup
    */
  def createNode(e: RxElement): (dom.Node, Cancelable) =
    def render(rx: RxElement): (dom.Node, Cancelable) =
      Try(rx.render) match
        case Success(r) =>
          traverse(r)
        case Failure(e) =>
          warn(s"Failed to render ${rx}: ${e.getMessage}", e)
          (dom.document.createElement("span"), Cancelable.empty)

    def traverse(v: Any): (dom.Node, Cancelable) =
      v match
        case h: DomElement =>
          val node       = createDomNode(h)
          val cancelable = h.traverseModifiers(m => renderTo(node, m))
          (node, cancelable)
        case l: LazyRxElement[?] =>
          // Evaluate the lazy value and traverse it directly
          traverse(l.value)
        case Embedded(v) =>
          traverse(v)
        case r: RxElement =>
          r.beforeRender
          val (n, c) = render(r)
          r.onMount(n)
          (n, Cancelable.merge(Cancelable(() => r.beforeUnmount), c))
        case d: dom.Node =>
          (d, Cancelable.empty)
        case rx: RxOps[?] =>
          // An Rx has no node of its own (e.g. RxElement(rx)), so render its section into a span
          val container = dom.document.createElement("span")
          (container, renderTo(container, Embedded(rx)))
        case other =>
          throw IllegalArgumentException(s"Unsupported top level element: ${other}. Use renderTo")

    traverse(e)
  end createNode

  private def newTextNode(s: String): dom.Text = dom.document.createTextNode(s)

  /**
    * One rendered item of a keyed list: its nodes run from `start` to `end`, inclusive.
    */
  private class KeyedItem(var value: Any, val start: dom.Node, val end: dom.Node):
    var cancelable: Cancelable = Cancelable.empty

    def dispose(): Unit = cancelable.cancel

  /**
    * Render a [[KeyedList]] between two empty text nodes at `anchor`. On each update, items with a
    * new key are rendered, items whose key is gone are removed, and the rest keep their nodes,
    * moved into the new order. An item whose value changed is rendered again.
    */
  private def renderKeyedList(
      parent: dom.Node,
      source: Rx[Seq[Any]],
      key: Any => Any,
      render: Any => DomNode,
      anchor: Option[dom.Node],
      renderItem: (DomNode, Option[dom.Node], RenderingContext) => Cancelable
  ): Cancelable =
    val listStart = newTextNode("")
    parent.mountHere(listStart, anchor)
    parent.mountHere(newTextNode(""), anchor)
    var items = Map.empty[Any, KeyedItem]

    def nodesOf(item: KeyedItem): List[dom.Node] =
      val b           = List.newBuilder[dom.Node]
      var n: dom.Node = item.start
      b += n
      while n ne item.end do
        n = n.nextSibling
        b += n
      b.result()

    def renderContent(item: KeyedItem): Unit =
      val ctx = RenderingContext()
      item.cancelable = renderItem(render(item.value), Some(item.end), ctx)
      ctx.onFinish()

    def update(values: Seq[Any]): Unit =
      // Keep the first item of each key, in order
      val latest = scala.collection.mutable.LinkedHashMap.empty[Any, Any]
      values.foreach { v =>
        val k = key(v)
        if latest.contains(k) then
          warn(s"Skipped an item with a repeated key in a keyed list: ${k}")
        else
          latest(k) = v
      }
      items.foreach { (k, item) =>
        if !latest.contains(k) then
          item.dispose()
          nodesOf(item).foreach(parent.removeChild)
      }
      // Walk the new order, moving or creating each item right after the previous one
      var cursor: dom.Node = listStart
      val next             = Map.newBuilder[Any, KeyedItem]
      latest.foreach { (k, v) =>
        val item =
          items.get(k) match
            case Some(existing) =>
              if cursor.nextSibling ne existing.start then
                val ref = cursor.nextSibling
                nodesOf(existing).foreach(n => parent.insertBefore(n, ref))
              if existing.value != v then
                existing.value = v
                existing.cancelable.cancel
                while existing.start.nextSibling ne existing.end do
                  parent.removeChild(existing.start.nextSibling)
                renderContent(existing)
              existing
            case None =>
              val created = KeyedItem(v, newTextNode(""), newTextNode(""))
              val ref     = cursor.nextSibling
              parent.insertBefore(created.start, ref)
              parent.insertBefore(created.end, ref)
              renderContent(created)
              created
        next += k -> item
        cursor = item.end
      }
      items = next.result()
    end update

    // As for an Rx section: an update can reach the list after an enclosing section cancelled it
    var cancelled    = false
    val subscription =
      RxRunner.runContinuously(source) {
        case _ if cancelled =>
        case OnNext(values) =>
          update(values.asInstanceOf[Seq[Any]])
        case OnError(e) =>
          warn(s"Error while rendering a keyed list: ${e.getMessage}", e)
        case OnFailure(e) =>
          warn(s"Error while rendering a keyed list: ${e.getMessage}", e)
        case OnCompletion =>
      }
    Cancelable { () =>
      cancelled = true
      try items.values.foreach(_.dispose())
      finally subscription.cancel
    }

  end renderKeyedList

  /**
    * Render a DomNode to an existing DOM node.
    *
    * @param node
    *   The target DOM node
    * @param domNode
    *   The node to render
    * @param modifier
    *   Optional modifier function for the rendered node
    * @return
    *   A Cancelable for cleanup
    */
  def renderTo(
      node: dom.Node,
      domNode: DomNode,
      modifier: dom.Node => dom.Node = identity
  ): Cancelable =
    val context = RenderingContext()
    val c       = renderToInternal(context, node, domNode, modifier)
    context.onFinish()
    c

  /**
    * Collects onRender hooks to call after DOM nodes are mounted.
    */
  private class RenderingContext():
    private var onRenderHooks = List.empty[() => Unit]

    def onFinish(): Unit = onRenderHooks.reverse.foreach(f => f())

    def addOnRenderHook(f: () => Unit): RenderingContext =
      onRenderHooks = f :: onRenderHooks
      this

  /**
    * Get the namespace of a DOM node.
    */
  private def getNodeNamespace(node: dom.Node): DomNamespace =
    node match
      case AnyRealm.Element(elem) =>
        Option(elem.namespaceURI) match
          case Some(DomNamespace.svg.uri) =>
            DomNamespace.svg
          case Some(DomNamespace.svgXLink.uri) =>
            DomNamespace.svgXLink
          case _ =>
            DomNamespace.xhtml
      case _ =>
        DomNamespace.xhtml

  /**
    * Get the tag name of a DOM node.
    */
  private def getNodeName(node: dom.Node): String =
    node match
      case AnyRealm.Element(elem) =>
        elem.tagName.toLowerCase
      case _ =>
        ""

  private def renderToInternal(
      context: RenderingContext,
      node: dom.Node,
      domNode: DomNode,
      modifier: dom.Node => dom.Node = identity
  ): Cancelable =
    // Get parent namespace context from the target node
    val parentNs   = getNodeNamespace(node)
    val parentName = getNodeName(node)

    def traverse(v: Any, anchor: Option[dom.Node], localContext: RenderingContext): Cancelable =
      v match
        case DomNode.empty =>
          Cancelable.empty
        case g: DomNodeGroup =>
          val cancelables = g.nodes.map(n => traverse(n, anchor, localContext))
          Cancelable.merge(cancelables)
        case e: DomElement =>
          val elem = createDomNode(e, parentName, parentNs, AnyRealm.documentOf(node))
          val c    = e.traverseModifiers(m => renderToInternal(localContext, elem, m))
          node.mountHere(elem, anchor)
          c
        case rx: RxOps[?] =>
          val (start, end) = node.createMountSection(anchor)
          var c1           = Cancelable.empty
          // An enclosing section or keyed item that re-renders on the same update can cancel this
          // one and remove its markers before the update reaches it. An RxVar skips a cancelled
          // subscriber, but other sources may not
          var cancelled                = false
          def fail(e: Throwable): Unit =
            node.clearMountSection(start, end)
            c1.cancel
            warn(s"Error while rendering ${rx}: ${e.getMessage}", e)
            c1 = Cancelable.empty
          val c2 =
            RxRunner.runContinuously(rx) {
              case _ if cancelled =>
              case OnNext(value)  =>
                node.clearMountSection(start, end)
                c1.cancel
                val ctx = RenderingContext()
                c1 = traverse(value, Some(start), ctx)
                ctx.onFinish()
              case OnError(e) =>
                fail(e)
              case OnFailure(e) =>
                // The stream ended, so nothing replaces what it rendered last
                fail(e)
              case OnCompletion =>
              // It (e.g., after Rx.const) keeps the last rendered value
            }
          // c1 is replaced on each update, so read it at cancel time
          Cancelable { () =>
            cancelled = true
            try c1.cancel
            finally c2.cancel
          }
        case kl: KeyedList[?, ?] =>
          val list = kl.asInstanceOf[KeyedList[Any, Any]]
          renderKeyedList(
            node,
            list.items,
            list.key,
            list.render,
            anchor,
            (item, at, ctx) => traverse(item, at, ctx)
          )
        case a: DomAttribute =>
          addAttribute(node, a)
        case vb: ValueBinding =>
          handleValueBinding(node, vb)
        case cb: CheckedBinding =>
          handleCheckedBinding(node, cb)
        // IntersectionObserver bindings
        case ib: IntersectionBinding =>
          handleIntersectionBinding(node, ib)
        case ieb: IntersectionEntryBinding =>
          handleIntersectionEntryBinding(node, ieb)
        case iob: IntersectionOnceBinding =>
          handleIntersectionOnceBinding(node, iob)
        // ResizeObserver bindings
        case rb: ResizeBinding =>
          handleResizeBinding(node, rb)
        case reb: ResizeEntryBinding =>
          handleResizeEntryBinding(node, reb)
        case rbd: ResizeBindingDebounced =>
          handleResizeBindingDebounced(node, rbd)
        // Click outside detection
        case cb: ClickOutsideBinding =>
          handleClickOutsideBinding(node, cb)
        case lb: EventListenerBinding =>
          val jsListener: js.Function1[dom.Event, Unit] = lb.listener
          node.addEventListener(lb.eventName, jsListener)
          Cancelable(() => node.removeEventListener(lb.eventName, jsListener))
        case om: OnMount =>
          node match
            case AnyRealm.HTMLElement(elem) =>
              om.attach(elem)
            case _ =>
              Cancelable.empty
        // Ref bindings
        case rb: RefBinding[?] =>
          node match
            case AnyRealm.Element(elem) =>
              rb.ref.asInstanceOf[DomRef[dom.Element]].set(elem)
              Cancelable(() => rb.ref.asInstanceOf[DomRef[dom.Element]].clear())
            case _ =>
              Cancelable.empty
        // Portal nodes
        case pn: PortalNode =>
          handlePortal(node, pn.targetId, pn.children)
        case pb: PortalToBody =>
          handlePortalToBody(node, pb.children)
        case pe: PortalToElement =>
          handlePortalToElement(pe.target, pe.children)
        case n: dom.Node =>
          node.mountHere(n, anchor)
          Cancelable.empty
        case e: Embedded =>
          traverse(e.v, anchor, localContext)
        case l: LazyRxElement[?] =>
          // RxElement(rx) renders a LazyRxElement, whose render returns itself
          traverse(l.value, anchor, localContext)
        case rx: RxElement =>
          rx.beforeRender
          Try(rx.render) match
            case Success(r) =>
              // Render at the anchor, so every node the element renders (a group, a section, a
              // keyed list) stays inside the enclosing section. The last of them is the node just
              // before the anchor, or the parent's last node without one.
              def lastRendered: dom.Node = anchor.fold(node.lastChild)(_.previousSibling)
              val before                 = lastRendered
              val c1                     = traverse(r, anchor, localContext)
              val elem                   = lastRendered
              if elem == null || (elem eq before) then
                // Rendered no node in place (e.g. only a Portal): nothing to modify or mount
                Cancelable.merge(Cancelable(() => rx.beforeUnmount), c1)
              else
                renderMounted(rx, localContext, elem, c1)
            case Failure(e) =>
              warn(s"Failed to render ${rx}: ${e.getMessage}", e)
              Cancelable(() => rx.beforeUnmount)
          end match
        case s: String =>
          val textNode = newTextNode(s)
          node.mountHere(textNode, anchor)
          Cancelable.empty
        case r: RawHtml =>
          val domNode = dom.document.createElement("span")
          domNode.innerHTML = r.html
          // Mounting a child moves it out of domNode, so take the first child until none is left
          while domNode.firstChild != null do
            node.mountHere(domNode.firstChild, anchor)
          Cancelable.empty
        case EntityRef(entityName) =>
          val domNode = dom.document.createElement("span")
          var entity  = entityName.trim
          if !entity.startsWith("&") then
            entity = s"&${entity}"
          if !entity.endsWith(";") then
            entity = s"${entity};"
          domNode.innerHTML = entity
          node.mountHere(domNode, anchor)
          Cancelable.empty
        case v: Int =>
          node.mountHere(newTextNode(v.toString), anchor)
          Cancelable.empty
        case v: Long =>
          node.mountHere(newTextNode(v.toString), anchor)
          Cancelable.empty
        case v: Float =>
          node.mountHere(newTextNode(v.toString), anchor)
          Cancelable.empty
        case v: Double =>
          node.mountHere(newTextNode(v.toString), anchor)
          Cancelable.empty
        case v: Char =>
          node.mountHere(newTextNode(v.toString), anchor)
          Cancelable.empty
        case b: Boolean =>
          node.mountHere(newTextNode(b.toString), anchor)
          Cancelable.empty
        case None =>
          Cancelable.empty
        case Some(x) =>
          traverse(x, anchor, localContext)
        case s: Iterable[?] =>
          val cancelables =
            for el <- s
            yield traverse(el, anchor, localContext)
          Cancelable.merge(cancelables)
        case other =>
          throw IllegalArgumentException(s"Unsupported type: ${other}")

    traverse(domNode, anchor = None, context)
  end renderToInternal

  private def removeStringFromAttributeValue(attrValue: String, toRemove: String): String =
    if attrValue == null then
      ""
    else
      attrValue.split("""\s+""").filter(x => x != toRemove).mkString(" ")

  private def removeStyleValue(styleValue: String, toRemove: String): String =
    if styleValue == null then
      ""
    else
      import scala.util.chaining.*
      val targetValueToRemove = toRemove.trim
      styleValue
        .trim
        .split(""";\s*""")
        .map(x => s"${x};")
        .filter(x => x != targetValueToRemove)
        .mkString("; ")
        .pipe(x =>
          if x.nonEmpty then
            s"${x};"
          else
            x
        )

  private def addAttribute(node: dom.Node, a: DomAttribute): Cancelable =
    val htmlNode = node.asInstanceOf[dom.HTMLElement]

    def traverse(v: Any): Cancelable =
      v match
        case null | None | false =>
          // For property-backed boolean attributes, also set the property to false
          a.name match
            case "checked" | "disabled" | "selected" | "muted" =>
              setDomProperty(node, a.name, false)
            case "value" =>
              setDomProperty(node, "value", "")
            case _ =>
              ()
          a.ns match
            case DomNamespace.xhtml =>
              htmlNode.removeAttribute(a.name)
            case ns =>
              htmlNode.removeAttributeNS(ns.uri, a.name)
          Cancelable.empty
        case Some(x) =>
          traverse(x)
        case rx: RxOps[?] =>
          var c1                       = Cancelable.empty
          def fail(e: Throwable): Unit =
            c1.cancel
            warn(s"Error while rendering ${rx}: ${e.getMessage}", e)
            c1 = Cancelable.empty
          val c2 =
            RxRunner.runContinuously(rx) {
              case OnNext(value) =>
                c1.cancel
                c1 = traverse(value)
              case OnError(e) =>
                fail(e)
              case OnFailure(e) =>
                // The stream ended, so nothing replaces what it rendered last
                fail(e)
              case OnCompletion =>
              // It (e.g., after Rx.const) keeps the last attribute value
            }
          // c1 is replaced on each update, so read it at cancel time
          Cancelable { () =>
            try c1.cancel
            finally c2.cancel
          }
        case f: Function0[?] =>
          node.setEventListener(a.name, (_: dom.Event) => f())
        case f: Function1[dom.Node @unchecked, ?] =>
          node.setEventListener(a.name, f)
        case _ =>
          val value =
            v match
              case true =>
                ""
              case _ =>
                v.toString
          a.name match
            case "style" =>
              val prev = htmlNode.style.cssText
              if prev.nonEmpty && a.append && value.nonEmpty then
                htmlNode.style.cssText = s"${prev} ${value}"
              else
                htmlNode.style.cssText = value
              Cancelable { () =>
                if htmlNode != null && a.append && value.nonEmpty then
                  val newAttributeValue = removeStyleValue(htmlNode.style.cssText, value)
                  htmlNode.style.cssText = newAttributeValue
              }
            // DOM properties that need direct property assignment
            case "value" =>
              setDomProperty(node, "value", v)
              Cancelable.empty
            case "checked" | "disabled" | "selected" | "muted" =>
              setDomProperty(node, a.name, v)
              Cancelable.empty
            case _ =>
              def removeAttribute(): Unit =
                a.ns match
                  case DomNamespace.xhtml =>
                    htmlNode.removeAttribute(a.name)
                  case ns =>
                    htmlNode.removeAttributeNS(ns.uri, a.name)

              def setAttribute(newAttrValue: String): Unit =
                a.ns match
                  case DomNamespace.xhtml =>
                    htmlNode.setAttribute(a.name, newAttrValue)
                  case ns =>
                    htmlNode.setAttributeNS(ns.uri, a.name, newAttrValue)

              val newAttrValue =
                if a.append && htmlNode.hasAttribute(a.name) then
                  s"${htmlNode.getAttribute(a.name)} ${value}"
                else
                  value
              setAttribute(newAttrValue)
              Cancelable { () =>
                if htmlNode != null && a.append && htmlNode.hasAttribute(a.name) then
                  val v = htmlNode.getAttribute(a.name)
                  if v != null then
                    val newAttrValue = removeStringFromAttributeValue(v, value)
                    removeAttribute()
                    if newAttrValue.nonEmpty then
                      setAttribute(newAttrValue)
              }
          end match

    traverse(a.v)
  end addAttribute

  /**
    * Set a DOM property directly on an element. Properties are different from attributes - they
    * reflect the current state of the element (e.g., input.value, checkbox.checked).
    */
  private def setDomProperty(node: dom.Node, name: String, value: Any): Unit =
    val dyn = node.asInstanceOf[js.Dynamic]
    value match
      case null | None | false =>
        name match
          case "value" =>
            dyn.updateDynamic("value")("")
          case "checked" | "disabled" | "muted" =>
            dyn.updateDynamic(name)(false)
          case "selected" =>
            dyn.updateDynamic(name)(false)
          case _ =>
            ()
      case true =>
        name match
          case "checked" | "disabled" | "selected" | "muted" =>
            dyn.updateDynamic(name)(true)
          case _ =>
            dyn.updateDynamic(name)(true)
      case Some(v) =>
        setDomProperty(node, name, v)
      case s: String =>
        dyn.updateDynamic(name)(s)
      case other =>
        dyn.updateDynamic(name)(other.toString)

  /**
    * Handle two-way binding for string values (text inputs, textareas, selects).
    */
  private def handleValueBinding(node: dom.Node, binding: ValueBinding): Cancelable =
    val dyn      = node.asInstanceOf[js.Dynamic]
    val variable = binding.variable

    // Guard flag to prevent infinite loops
    var isUpdating = false

    // 1. Subscribe to RxVar changes -> update DOM property
    val rxCancelable =
      RxRunner.runContinuously(variable) { ev =>
        ev match
          case OnNext(newValue: String @unchecked) =>
            if !isUpdating then
              isUpdating = true
              dyn.value = newValue
              isUpdating = false
          case _ =>
            ()
      }

    // 2. Listen to DOM events -> update RxVar
    val eventName =
      if binding.useChangeEvent then
        "change"
      else
        "input"
    val listener =
      (e: dom.Event) =>
        if !isUpdating then
          isUpdating = true
          val domValue = dyn.value.asInstanceOf[String]
          if domValue != variable.get then
            variable := domValue
          isUpdating = false
    Cancelable.merge(rxCancelable, listenBeforeHandlers(node, eventName, listener))
  end handleValueBinding

  /**
    * Handle two-way binding for boolean values (checkboxes).
    */
  private def handleCheckedBinding(node: dom.Node, binding: CheckedBinding): Cancelable =
    val dyn      = node.asInstanceOf[js.Dynamic]
    val variable = binding.variable

    // Guard flag to prevent infinite loops
    var isUpdating = false

    // 1. Subscribe to RxVar changes -> update DOM property
    val rxCancelable =
      RxRunner.runContinuously(variable) { ev =>
        ev match
          case OnNext(newValue: Boolean @unchecked) =>
            if !isUpdating then
              isUpdating = true
              dyn.checked = newValue
              isUpdating = false
          case _ =>
            ()
      }

    // 2. Listen to DOM change event -> update RxVar
    val listener =
      (e: dom.Event) =>
        if !isUpdating then
          isUpdating = true
          val domValue = dyn.checked.asInstanceOf[Boolean]
          if domValue != variable.get then
            variable := domValue
          isUpdating = false
    Cancelable.merge(rxCancelable, listenBeforeHandlers(node, "change", listener))
  end handleCheckedBinding

  /**
    * Listen in the capture phase, which runs before the element's own `on*` handlers and listeners
    * whatever the order they were added in, so a user's handler sees the updated variable. A custom
    * element sets its value in listeners of its inner elements, which run after the capture phase.
    */
  private def listenBeforeHandlers(
      node: dom.Node,
      eventName: String,
      listener: dom.Event => Unit
  ): Cancelable =
    val jsListener: js.Function1[dom.Event, Unit] = listener
    val isCustomElement                           = node.nodeName.contains("-")
    node.addEventListener(eventName, jsListener, useCapture = !isCustomElement)
    Cancelable(() => node.removeEventListener(eventName, jsListener, useCapture = !isCustomElement))

  /**
    * An `IntersectionObserver` from the window `elem` is in: the default root is the viewport of
    * the window the observer comes from.
    */
  private def intersectionObserver(
      elem: dom.Element,
      config: IntersectionConfig,
      callback: (js.Array[IntersectionObserverEntry], IntersectionObserver) => Unit
  ): IntersectionObserver = AnyRealm
    .construct(
      elem,
      "IntersectionObserver",
      js.Any.fromFunction2(callback),
      IntersectionObserverInit(config)
    )
    .asInstanceOf[IntersectionObserver]

  /**
    * Handle IntersectionObserver binding that updates a boolean RxVar.
    */
  private def handleIntersectionBinding(node: dom.Node, binding: IntersectionBinding): Cancelable =
    val elem     = node.asInstanceOf[dom.Element]
    val variable = binding.target
    val config   = binding.config

    val observer = intersectionObserver(
      elem,
      config,
      (entries, _) =>
        entries
          .lastOption
          .foreach { entry =>
            variable := entry.isIntersecting
          }
    )
    observer.observe(elem)
    Cancelable(() => observer.disconnect())
  end handleIntersectionBinding

  /**
    * Handle IntersectionObserver binding that updates an RxVar with full entry details.
    */
  private def handleIntersectionEntryBinding(
      node: dom.Node,
      binding: IntersectionEntryBinding
  ): Cancelable =
    val elem     = node.asInstanceOf[dom.Element]
    val variable = binding.target
    val config   = binding.config

    val observer = intersectionObserver(
      elem,
      config,
      (entries, _) =>
        entries
          .lastOption
          .foreach { entry =>
            variable :=
              Some(
                IntersectionEntry(
                  isIntersecting = entry.isIntersecting,
                  intersectionRatio = entry.intersectionRatio,
                  boundingClientRect = entry.boundingClientRect,
                  rootBounds = Option(entry.rootBounds),
                  target = entry.target
                )
              )
          }
    )
    observer.observe(elem)
    Cancelable(() => observer.disconnect())
  end handleIntersectionEntryBinding

  /**
    * Handle IntersectionObserver binding that calls a callback once when visible.
    */
  private def handleIntersectionOnceBinding(
      node: dom.Node,
      binding: IntersectionOnceBinding
  ): Cancelable =
    val elem     = node.asInstanceOf[dom.Element]
    val callback = binding.callback
    val config   = binding.config

    lazy val observer: IntersectionObserver = intersectionObserver(
      elem,
      config,
      (entries, _) =>
        if entries.exists(_.isIntersecting) then
          callback()
          observer.disconnect()
    )
    observer.observe(elem)
    Cancelable(() => observer.disconnect())
  end handleIntersectionOnceBinding

  /**
    * Handle ResizeObserver binding that updates an RxVar with (width, height).
    */
  private def handleResizeBinding(node: dom.Node, binding: ResizeBinding): Cancelable =
    val elem     = node.asInstanceOf[dom.Element]
    val variable = binding.target

    val observer = AnyRealm.resizeObserver(
      elem,
      (entries, _) =>
        entries
          .headOption
          .foreach { entry =>
            val rect = entry.contentRect
            variable := (rect.width, rect.height)
          }
    )
    observer.observe(elem)
    Cancelable(() => observer.disconnect())
  end handleResizeBinding

  /**
    * Handle ResizeObserver binding that updates an RxVar with full entry details.
    */
  private def handleResizeEntryBinding(node: dom.Node, binding: ResizeEntryBinding): Cancelable =
    val elem     = node.asInstanceOf[dom.Element]
    val variable = binding.target

    val observer = AnyRealm.resizeObserver(
      elem,
      (entries, _) =>
        entries
          .headOption
          .foreach { entry =>
            variable :=
              Some(
                ResizeEntry(
                  contentRect = entry.contentRect.asInstanceOf[dom.DOMRect],
                  target = entry.target
                )
              )
          }
    )
    observer.observe(elem)
    Cancelable(() => observer.disconnect())
  end handleResizeEntryBinding

  /**
    * Handle ResizeObserver binding with debouncing.
    */
  private def handleResizeBindingDebounced(
      node: dom.Node,
      binding: ResizeBindingDebounced
  ): Cancelable =
    val elem       = node.asInstanceOf[dom.Element]
    val variable   = binding.target
    val debounceMs = binding.debounceMs
    val win        = AnyRealm.windowOf(elem)

    var timeoutId: js.UndefOr[Int] = js.undefined

    val observer = AnyRealm.resizeObserver(
      elem,
      (entries, _) =>
        entries
          .headOption
          .foreach { entry =>
            timeoutId.foreach(id => win.clearTimeout(id))
            timeoutId = win.setTimeout(
              () =>
                val rect = entry.contentRect
                variable := (rect.width, rect.height)
              ,
              debounceMs
            )
          }
    )
    observer.observe(elem)
    Cancelable { () =>
      timeoutId.foreach(id => win.clearTimeout(id))
      observer.disconnect()
    }
  end handleResizeBindingDebounced

  /**
    * The mounts to report once the current task ends, in render order. One observer reports all of
    * them: an observer for each component on a shared parent would get a record of every later
    * sibling, which makes n siblings cost n² records.
    */
  private var pendingMounts: Option[js.Array[() => Unit]] = None

  private def reportMountLater(report: () => Unit): Unit =
    pendingMounts match
      case Some(reports) =>
        reports.push(report)
      case None =>
        val reports = js.Array(report)
        pendingMounts = Some(reports)
        runAfterMutations { () =>
          // What a report renders goes into the next batch
          pendingMounts = None
          runReports(reports, 0)
        }

  /**
    * Run the reports from index `from`. One that throws ends this callback, so that the browser
    * reports its error, and the rest run in another one.
    */
  private def runReports(reports: js.Array[() => Unit], from: Int): Unit =
    var next = from
    try
      while next < reports.length do
        next += 1
        reports(next - 1)()
    finally
      if next < reports.length then
        runAfterMutations(() => runReports(reports, next))

  /**
    * Run `f` when the browser reports the DOM changes of the current task. It uses an observer, not
    * `queueMicrotask`, to keep `onMount` in order with the app's own mutation observers. The
    * observed node is never in a document, so `f` runs whichever window the changes are in.
    */
  private def runAfterMutations(f: () => Unit): Unit =
    val signal                     = newTextNode("")
    val observer: MutationObserver = MutationObserver { (_, obs) =>
      obs.disconnect()
      f()
    }
    observer.observe(
      signal,
      new MutationObserverInit:
        characterData = true
    )
    signal.data = "changed"

  /**
    * Apply an RxElement's modifiers to the last node it rendered (`elem`, already in place), and
    * schedule its `onMount`.
    */
  private def renderMounted(
      rx: RxElement,
      localContext: RenderingContext,
      elem: dom.Node,
      c1: Cancelable
  ): Cancelable =
    val c2 = rx.traverseModifiers(m => renderToInternal(localContext, elem, m))
    // The report comes after this render, when the element may be unmounted again
    var unmounted = false
    reportMountLater { () =>
      if !unmounted then
        elem match
          case AnyRealm.Element(e) if Option(e.id).exists(_.nonEmpty) =>
            val elementId = e.id
            // The element's own document: it may be mounted in another window, such as a panel
            // detached from a Dock
            def found: Boolean = Option(e.ownerDocument).exists(d =>
              Option(d.getElementById(elementId)).isDefined
            )
            if found then
              rx.onMount(elem)
            else
              dom
                .window
                .setTimeout(
                  () =>
                    if found && !unmounted then
                      rx.onMount(elem),
                  0
                )
          case _ =>
            // No ID or not an element, call onMount directly
            rx.onMount(elem)
    }
    val unmount = Cancelable { () =>
      unmounted = true
      rx.beforeUnmount
    }
    Cancelable.merge(unmount, Cancelable.merge(c1, c2))

  end renderMounted

  /**
    * Handle click outside detection by registering a document-level mousedown listener.
    *
    * Uses setTimeout(0) to avoid catching the opening click that triggered this binding.
    */
  private def handleClickOutsideBinding(node: dom.Node, binding: ClickOutsideBinding): Cancelable =
    val elem     = node.asInstanceOf[dom.Element]
    val callback = binding.callback
    // The window the element is in, such as one a Dock panel is detached into
    val doc = AnyRealm.documentOf(elem)
    val win = AnyRealm.windowOf(elem)

    var listener: js.UndefOr[js.Function1[dom.Event, Unit]] = js.undefined

    val setupId = win.setTimeout(
      () =>
        val handler: js.Function1[dom.Event, Unit] =
          (event: dom.Event) =>
            event match
              case AnyRealm.MouseEvent(me) =>
                val target = me.target.asInstanceOf[dom.Node]
                if target != null && !elem.contains(target) then
                  callback(me)
              case _ =>
                ()
        listener = handler
        doc.addEventListener("mousedown", handler)
      ,
      0
    )

    Cancelable { () =>
      win.clearTimeout(setupId)
      listener.foreach(l => doc.removeEventListener("mousedown", l))
    }
  end handleClickOutsideBinding

  /**
    * Handle Portal rendering to a target element by ID, in the document `node` belongs to.
    */
  private def handlePortal(node: dom.Node, targetId: String, children: Seq[DomNode]): Cancelable =
    val doc    = AnyRealm.documentOf(node)
    val target =
      doc.getElementById(targetId) match
        case null =>
          val elem = doc.createElement("div")
          elem.setAttribute("id", targetId)
          doc.body.appendChild(elem)
          elem
        case existing =>
          existing
    handlePortalToElement(target, children)

  /**
    * Handle Portal rendering to the body of the document `node` belongs to.
    */
  private def handlePortalToBody(node: dom.Node, children: Seq[DomNode]): Cancelable =
    handlePortalToElement(AnyRealm.documentOf(node).body, children)

  /**
    * Handle Portal rendering to a specific element.
    */
  private def handlePortalToElement(target: dom.Element, children: Seq[DomNode]): Cancelable =
    // Create a container for this portal instance
    val container = AnyRealm.documentOf(target).createElement("div")
    target.appendChild(container)

    // Render children into container
    val cancelables = children.map(child => renderTo(container, child))

    Cancelable.merge(Cancelable.merge(cancelables), Cancelable(() => detach(container)))
  end handlePortalToElement

  /** Remove a portal's container; a no-op when it is already detached, so cancel may run twice. */
  private def detach(container: dom.Node): Unit =
    if container.parentNode != null then
      container.parentNode.removeChild(container)

  extension (node: dom.Node)
    private def eval(v: Any): Cancelable =
      v match
        case rx: RxOps[?] =>
          rx.run(_ => ())
        case Some(v) =>
          eval(v)
        case s: Iterable[?] =>
          val cancellables =
            for x <- s
            yield eval(x)
          Cancelable.merge(cancellables)
        case _ =>
          Cancelable.empty

    def setEventListener[A, U](key: String, listener: A => U): Cancelable =
      val dyn         = node.asInstanceOf[js.Dynamic]
      var c1          = Cancelable.empty
      val newListener =
        (e: A) =>
          c1.cancel
          c1 = eval(listener(e))
      dyn.updateDynamic(key)(newListener)
      Cancelable { () =>
        c1.cancel
        dyn.updateDynamic(key)(null)
      }

    /**
      * Two empty text nodes that bracket a section, placed at `anchor` (or at the end). Content
      * goes in before `start`; the section runs from `end` to `start`.
      */
    def createMountSection(anchor: Option[dom.Node]): (dom.Node, dom.Node) =
      val start = newTextNode("")
      val end   = newTextNode("")
      node.mountHere(end, anchor)
      node.mountHere(start, anchor)
      (start, end)

    def mountHere(child: dom.Node, start: Option[dom.Node]): Unit =
      start.fold(node.appendChild(child))(point => node.insertBefore(child, point))
      ()

    def clearMountSection(start: dom.Node, end: dom.Node): Unit =
      val next = start.previousSibling
      if next != end then
        node.removeChild(next)
        clearMountSection(start, end)

  end extension

end DomRenderer
