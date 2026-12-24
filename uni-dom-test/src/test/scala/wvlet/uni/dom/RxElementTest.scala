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

import wvlet.uni.test.UniTest
import wvlet.uni.rx.{Cancelable, Rx}
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import org.scalajs.dom
import scala.language.implicitConversions
import scala.scalajs.js

class RxElementTest extends UniTest:

  test("create custom RxElement") {
    var beforeRenderCalled  = false
    var onMountCalled       = false
    var beforeUnmountCalled = false

    class TestElement extends RxElement:
      override def render: RxElement        = div("test")
      override def beforeRender: Unit       = beforeRenderCalled = true
      override def onMount(node: Any): Unit = onMountCalled = true
      override def beforeUnmount: Unit      = beforeUnmountCalled = true

    val elem = TestElement()
    elem shouldMatch { case _: RxElement =>
    }
  }

  test("RxElement.apply with element") {
    val wrapped = RxElement(div("test"))
    wrapped shouldMatch { case _: RxElement =>
    }
    wrapped.render shouldMatch { case _: DomElement =>
    }
  }

  test("LazyRxElement defers evaluation") {
    var evaluated = false
    val lazyElem  = LazyRxElement { () =>
      evaluated = true
      div("lazy")
    }
    evaluated shouldBe false
    lazyElem.value
    evaluated shouldBe true
  }

  test("Embedded wraps values") {
    val embedded = Embedded("test")
    embedded.v shouldBe "test"
  }

  test("traverseModifiers processes all modifiers") {
    val elem  = div(cls -> "a", id -> "b", span("text"))
    var count = 0
    elem.traverseModifiers { node =>
      count += 1
      Cancelable.empty
    }
    count shouldBe 3
  }

  test("nested RxElement") {
    class Inner extends RxElement:
      override def render: RxElement = span("inner")

    class Outer extends RxElement:
      override def render: RxElement = div(Inner())

    val outer = Outer()
    outer shouldMatch { case _: RxElement =>
    }
  }

  test("RxElement with reactive content") {
    val counter = Rx.variable(0)

    class Counter extends RxElement:
      override def render: RxElement = div(cls -> "counter", counter.map(c => span(s"Count: ${c}")))

    val elem = Counter()
    elem shouldMatch { case _: RxElement =>
    }
  }

  test("primitive literals convert to RxElement") {
    // Mirrors the airframe-rx-html pattern of helpers taking `RxElement` so they
    // accept primitive literals at the call site. The explicit `RxElement` type
    // ascription is what forces the compiler to apply the new conversion (without
    // it, the existing `String -> DomNode` conversion would satisfy the expression).
    val s: RxElement = "Editor"
    val i: RxElement = 7
    val l: RxElement = 7L
    val f: RxElement = 1.5f
    val d: RxElement = 1.5
    val b: RxElement = true
    val c: RxElement = 'A'

    s shouldMatch { case Embedded("Editor") =>
    }
    i shouldMatch { case Embedded(7) =>
    }
    l shouldMatch { case Embedded(7L) =>
    }
    f shouldMatch { case Embedded(1.5f) =>
    }
    d shouldMatch { case Embedded(1.5) =>
    }
    b shouldMatch { case Embedded(true) =>
    }
    c shouldMatch { case Embedded('A') =>
    }
  }

  test("reactive and collection values convert to RxElement") {
    val rxVar         = Rx.variable(1)
    val rx: RxElement = rxVar.map(_ + 1)
    rx shouldMatch { case Embedded(_) =>
    }

    val opt: RxElement = Option("hello")
    opt shouldMatch { case Embedded(Some("hello")) =>
    }

    val seq: RxElement = Seq("a", "b")
    seq shouldMatch { case Embedded(Seq("a", "b")) =>
    }

    val lst: RxElement = List(1, 2, 3)
    lst shouldMatch { case Embedded(List(1, 2, 3)) =>
    }
  }

  // The new conversions widen what compiles as an `RxElement`. Verify the existing
  // `renderTo` extension still mounts these widened roots correctly — i.e. that the
  // type-system widening matches the runtime behavior for every conversion target.
  // (Regression guard suggested by codex review on PR #529.)
  private def freshTarget(id: String): dom.Element =
    Option(dom.document.getElementById(id)).foreach(prev => prev.parentNode.removeChild(prev))
    val n = dom.document.createElement("div")
    n.setAttribute("id", id)
    dom.document.body.appendChild(n)
    n

  test("string-typed-as-RxElement mounts as text via renderTo") {
    val target       = freshTarget("rx-elem-mount-string")
    val s: RxElement = "hello"
    val rendered     = s.renderTo("rx-elem-mount-string")
    target.textContent shouldBe "hello"
    rendered.cancelable.cancel
  }

  test("int-typed-as-RxElement mounts as text via renderTo") {
    val target       = freshTarget("rx-elem-mount-int")
    val i: RxElement = 42
    val rendered     = i.renderTo("rx-elem-mount-int")
    target.textContent shouldBe "42"
    rendered.cancelable.cancel
  }

  test("Rx-typed-as-RxElement mounts and updates via renderTo") {
    val target       = freshTarget("rx-elem-mount-rx")
    val counter      = Rx.variable(0)
    val r: RxElement = counter.map(n => s"count=${n}")
    val rendered     = r.renderTo("rx-elem-mount-rx")
    target.textContent shouldBe "count=0"
    counter := 7
    target.textContent shouldBe "count=7"
    rendered.cancelable.cancel
  }

  test("Seq-typed-as-RxElement mounts each element via renderTo") {
    val target         = freshTarget("rx-elem-mount-seq")
    val seq: RxElement = Seq("a", "b", "c")
    val rendered       = seq.renderTo("rx-elem-mount-seq")
    target.textContent shouldBe "abc"
    rendered.cancelable.cancel
  }

  test("Option-typed-as-RxElement mounts the inner value via renderTo") {
    val target         = freshTarget("rx-elem-mount-opt")
    val opt: RxElement = Option("present")
    val rendered       = opt.renderTo("rx-elem-mount-opt")
    target.textContent shouldBe "present"
    rendered.cancelable.cancel
  }

  test("an element unmounted right after it rendered gets no onMount") {
    class Probe(attrs: DomNode*) extends RxElement:
      var events                            = Seq.empty[String]
      override def render: RxElement        = div(attrs*)
      override def onMount(node: Any): Unit = events :+= "mount"
      override def beforeUnmount: Unit      = events :+= "unmount"

    val plain  = Probe()
    val withId = Probe(id -> "early-unmount")
    Seq(plain, withId).foreach(p => mount(p).unmount())
    settle().map { _ =>
      plain.events shouldBe Seq("unmount")
      withId.events shouldBe Seq("unmount")
    }
  }

  // Counts its mounts and unmounts, and renders `content`
  private class Lifecycle(content: => RxElement) extends RxElement:
    var events                            = Seq.empty[String]
    override def render: RxElement        = content
    override def onMount(node: Any): Unit = events :+= "mount"
    override def beforeUnmount: Unit      = events :+= "unmount"

  // Components around one element, the innermost first
  private def nested(levels: Int, attrs: DomNode*): Seq[Lifecycle] = (1 until levels).scanLeft(
    Lifecycle(div(attrs*))
  )((inner, _) => Lifecycle(inner))

  test("nested components each get one onMount and one beforeUnmount") {
    val cases = Seq(nested(2), nested(3), nested(2, id -> "nested-2"), nested(4, id -> "nested-4"))
    val mounted = cases.map(c => mount(c.last))
    settle().map { _ =>
      cases.flatten.foreach(_.events shouldBe Seq("mount"))
      mounted.foreach(_.unmount())
      cases.flatten.foreach(_.events shouldBe Seq("mount", "unmount"))
    }
  }

  test("nested components unmounted right after they rendered get no onMount") {
    val cases = Seq(nested(3), nested(3, id -> "nested-early"))
    cases.foreach(c => mount(c.last).unmount())
    settle().map { _ =>
      cases.flatten.foreach(_.events shouldBe Seq("unmount"))
    }
  }

  test("nested components mounted again get onMount again") {
    val levels = nested(3, id -> "nested-again")
    val shown  = Rx.variable(true)
    mount(
      div(
        shown.map {
          case true =>
            levels.last
          case false =>
            DomNode.empty
        }
      )
    )
    settle()
      .flatMap { _ =>
        shown := false
        shown := true
        settle()
      }
      .map { _ =>
        levels.foreach(_.events shouldBe Seq("mount", "unmount", "mount"))
      }
  }

  test("moving a component runs neither hook again") {
    val byKey = Seq("a", "b", "c").map(k => k -> nested(2, id -> s"nested-move-${k}")).toMap
    val keys  = Rx.variable(Seq("a", "b", "c"))
    val m     = mount(div(each(keys)(identity)(k => byKey(k).last)))
    // Before the first mount is reported, and after
    keys := Seq("c", "a", "b")
    settle()
      .flatMap { _ =>
        keys := Seq("b", "c", "a")
        settle()
      }
      .map { _ =>
        m.query.queryAll("[id^=nested-move]").map(_.id.last.toString) shouldBe Seq("b", "c", "a")
        byKey.values.flatten.foreach(_.events shouldBe Seq("mount"))
      }
  }

  test("nested components attached after they rendered get one onMount") {
    val kept   = nested(3, id -> "nested-late")
    val closed = nested(3, id -> "nested-late-closed")
    // Rendered outside the document, so the renderer looks their ids up again from a timer
    val container    = dom.document.createElement("div")
    val keep         = DomRenderer.renderTo(container, kept.last)
    val close        = DomRenderer.renderTo(container, closed.last)
    var beforeAttach = Seq.empty[String]
    // Runs after the renderer's observers and before their timers
    js.Promise
      .resolve[Unit](())
      .`then`[Unit] { _ =>
        beforeAttach = (kept ++ closed).flatMap(_.events)
        dom.document.body.appendChild(container)
        close.cancel
      }
    settle().map { _ =>
      keep.cancel
      dom.document.body.removeChild(container)
      beforeAttach shouldBe Nil
      kept.foreach(_.events shouldBe Seq("mount", "unmount"))
      closed.foreach(_.events shouldBe Seq("unmount"))
    }
  }

  /** What the mutation observers of the page did; `open` ones are still observing. */
  private case class ObserverCount(created: Int, records: Int, open: Int, errors: Int)

  /**
    * Counts the observers created during `body` and until the page settles. Errors of their
    * callbacks are counted and not thrown, since the test runner stops at an uncaught error.
    */
  private def countObservers(body: => Unit): Rx[ObserverCount] =
    val count = js
      .Dynamic
      .global
      .eval("""(() => {
        const Original = window.MutationObserver
        const count = { created: 0, records: 0, open: 0, errors: 0 }
        window.MutationObserver = class extends Original {
          constructor(f) {
            super((records, o) => {
              count.records += records.length
              try { f(records, o) } catch (e) { count.errors++ }
            })
            count.created++
          }
          observe(...args) { if (!this.on) count.open++; this.on = true; super.observe(...args) }
          disconnect() { if (this.on) count.open--; this.on = false; super.disconnect() }
        }
        count.restore = () => { window.MutationObserver = Original }
        return count
      })()""")
    try
      body
    catch
      case e: Throwable =>
        count.restore()
        throw e
    settle().map { _ =>
      count.restore()
      def int(name: String): Int = count.selectDynamic(name).asInstanceOf[Int]
      ObserverCount(int("created"), int("records"), int("open"), int("errors"))
    }

  end countObservers

  test("sibling components share one observer, however many they are") {
    val n     = 200
    val items = Rx.variable(Seq.empty[Int])
    val added = (0 until n).map(_ => Lifecycle(span("x")))
    mount(div(each(items)(identity)(i => added(i))))
    val rendered = (0 until n).map(_ => Lifecycle(span("x")))
    val wrapped  = (0 until n).map(_ => nested(2))
    countObservers {
      mount(div(rendered, wrapped.map(_.last)))
      items := (0 until n)
    }.flatMap { c =>
        c shouldBe ObserverCount(created = 1, records = 1, open = 0, errors = 0)
        (rendered ++ wrapped.flatten ++ added).foreach(_.events shouldBe Seq("mount"))
        countObservers {
          items := Seq(0)
        }
      }
      .map { c =>
        c shouldBe ObserverCount(created = 0, records = 0, open = 0, errors = 0)
        added.head.events shouldBe Seq("mount")
        added.tail.foreach(_.events shouldBe Seq("mount", "unmount"))
      }
  }

  test("no observer stays open for an element that is never attached") {
    val probes = Seq(nested(2), nested(2, id -> "never-attached")).map(_.last)
    countObservers {
      probes.foreach(p => DomRenderer.renderTo(dom.document.createElement("div"), p))
      mount(Lifecycle(div())).unmount()
    }.map { c =>
      c.open shouldBe 0
      // Without an id the renderer can't tell that the element is outside the document
      probes.map(_.events) shouldBe Seq(Seq("mount"), Nil)
    }
  }

  test("onMount runs in render order, inner before outer, before later promises") {
    var order = Seq.empty[String]
    class Named(name: String, content: => RxElement) extends RxElement:
      override def render: RxElement        = content
      override def onMount(node: Any): Unit = order :+= name

    // The app's own observer was there first, so it sees the change first
    val target   = freshTarget("rx-elem-order")
    val observer = dom.MutationObserver((_, _) => order :+= "observer")
    observer.observe(
      target,
      new dom.MutationObserverInit:
        childList = true
    )
    Named("a-outer", Named("a-inner", div(Named("a-child", span("x"))))).renderTo("rx-elem-order")
    js.Promise.resolve[Unit](()).`then`[Unit](_ => order :+= "promise")
    Named("b", div("x")).renderTo("rx-elem-order")
    settle().map { _ =>
      observer.disconnect()
      order shouldBe Seq("observer", "a-child", "a-inner", "a-outer", "b", "promise")
    }
  }

  test("a component rendered by onMount gets its own onMount") {
    val late = Lifecycle(span("late"))
    class Host extends RxElement:
      override def render: RxElement        = div()
      override def onMount(node: Any): Unit = DomRenderer.renderTo(
        node.asInstanceOf[dom.Node],
        late
      )

    mount(Host())
    settle().map(_ => late.events shouldBe Seq("mount"))
  }

  test("an onMount that throws doesn't stop the others") {
    class Failing extends RxElement:
      override def render: RxElement        = div()
      override def onMount(node: Any): Unit = throw IllegalStateException("from onMount")

    val before = Lifecycle(div())
    val after  = Lifecycle(div())
    countObservers {
      mount(div(before, Failing(), Failing(), after))
    }.map { c =>
      (c.errors, c.open) shouldBe (2, 0)
      Seq(before, after).foreach(_.events shouldBe Seq("mount"))
    }
  }

end RxElementTest
