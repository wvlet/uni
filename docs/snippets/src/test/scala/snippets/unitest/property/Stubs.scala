/* Names the property.md snippets use without defining them. */
package snippets.unitest.property

// Fragments that use names an earlier `test` fence imported: a test fence is its own class, so its
// imports do not reach later fences
export wvlet.uni.test.check.{Arbitrary, Gen}

// Property-based testing: the Shrink fence refers to the Point of an earlier test fence
case class Point(x: Int, y: Int)

// A round trip that the derived Shape generator exercises
object Renderer:
  private val shown        = scala.collection.mutable.Map.empty[String, Any]
  def show(a: Any): String =
    val s = a.toString
    shown(s) = a
    s

  def parse(s: String): Any = shown(s)
