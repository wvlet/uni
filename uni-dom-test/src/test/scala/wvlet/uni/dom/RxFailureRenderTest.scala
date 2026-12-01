package wvlet.uni.dom

import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Rx, RxTimeProvider}
import wvlet.uni.test.UniTest

import scala.concurrent.ExecutionContext
import scala.concurrent.Promise
import scala.language.implicitConversions

/** A stream that ends with OnFailure is rendered as one that reported an OnError */
class RxFailureRenderTest extends UniTest:

  private given ExecutionContext = ExecutionContext.parasitic

  private def render(node: DomNode): (dom.Element, wvlet.uni.rx.Cancelable) =
    val (n, c) = DomRenderer.createNode(div(node))
    (n.asInstanceOf[dom.Element], c)

  test("a failed stream clears its section") {
    val v         = Rx.variable("a")
    val (root, c) = render(span(v.map(x => b(x))))
    root.textContent shouldBe "a"
    v.setException(IllegalStateException("bad"))
    root.textContent shouldBe ""
    c.cancel
  }

  test("a timed-out stream clears its section") {
    given time: wvlet.uni.rx.ManualTimeProvider = RxTimeProvider.manual()
    val never                                   = Rx.future(Promise[String]().future)
    val v                                       = Rx.variable(0)
    val (root, c)                               = render(
      span(
        v.flatMap(x =>
          if x == 0 then
            Rx.single("a")
          else
            never.timeout(100)
        )
      )
    )
    root.textContent shouldBe "a"
    v := 1
    time.advance(100)
    root.textContent shouldBe ""
    c.cancel
  }

  test("a failed stream cancels what its last attribute value subscribed") {
    val inner  = Rx.variable("x")
    val v      = Rx.variable(0)
    var stops  = 0
    val (_, c) = render(
      span(
        id ->
          v.map(_ =>
            inner.onCancel {
              stops += 1
            }
          )
      )
    )
    v.setException(IllegalStateException("bad"))
    stops shouldBe 1
    c.cancel
  }

end RxFailureRenderTest
