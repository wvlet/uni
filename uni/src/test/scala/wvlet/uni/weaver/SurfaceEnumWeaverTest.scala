package wvlet.uni.weaver

import wvlet.uni.surface.{EnumSurface, Surface}
import wvlet.uni.test.UniTest

object GenericEnums:
  enum Maybe[+A]:
    case Just(value: A)
    case Empty

  case class Point(x: Int, y: Int)

  enum Tree[A]:
    case Leaf(value: A)
    case Node(left: Tree[A], right: Tree[A])

  enum Outcome[+E, +A]:
    case Failed(error: E)
    case Done(value: A)

  // Its cases fix or rename the type argument
  enum Term[T]:
    case Num(value: Int)     extends Term[Int]
    case Same[X](value: X)   extends Term[X]
    case Pair[X](a: X, b: X) extends Term[X]

  // The argument of the enum doesn't determine X
  enum Hidden[T]:
    case Wrapped[X](value: X) extends Hidden[Int]

  enum Measure[T]:
    case Meter extends Measure[Int]
    case Gram  extends Measure[Double]

/**
  * Weaver.fromSurface must encode enums with parameterized cases exactly like `derives Weaver`, so
  * RPC/HTTP code (which resolves codecs from a Surface) and derived codecs can read each other's
  * data.
  */
class SurfaceEnumWeaverTest extends UniTest:
  import RecursiveSumTypeWeaverTest.*

  private def surfaceWeaver[A](surface: Surface): Weaver[A] = Weaver
    .fromSurface(surface)
    .asInstanceOf[Weaver[A]]

  private val tree: ENode = ENode.Split(
    Dir.Row,
    Seq(
      ENode.Group(Seq("a", "b"), Some("a")),
      ENode.Split(Dir.Column, Seq(ENode.Group(Seq.empty, None)), Seq(0.3, 0.7))
    ),
    Seq(0.5, 0.5)
  )

  private val expr: Expr = Expr.Add(Expr.Succ(Expr.Zero), Some(Expr.Add(Expr.Zero, None)))

  test("encode a recursive enum like the derived codec") {
    val w     = surfaceWeaver[ESaved](Surface.of[ESaved])
    val saved = ESaved(1, tree)
    val json  = w.toJson(saved)
    json shouldBe Weaver.toJson(saved)
    w.fromJson(json) shouldBe saved
  }

  test("encode a singleton case of an enum with parameterized cases as an object") {
    val w = surfaceWeaver[Expr](Surface.of[Expr])
    w.toJson(Expr.Zero) shouldBe """{"@type":"Zero"}"""
    w.toJson(Expr.Zero) shouldBe Weaver.toJson[Expr](Expr.Zero)
    w.fromJson("""{"@type":"Zero"}""") shouldBe Expr.Zero
  }

  test("round-trip an enum recursive through Option") {
    val w    = surfaceWeaver[Expr](Surface.of[Expr])
    val json = w.toJson(expr)
    json shouldBe Weaver.toJson(expr)
    w.fromJson(json) shouldBe expr
  }

  test("read data written by the derived codec, and the reverse") {
    val w = surfaceWeaver[ENode](Surface.of[ENode])
    w.fromJson(Weaver.toJson(tree)) shouldBe tree
    Weaver.fromJson[ENode](w.toJson(tree)) shouldBe tree
    Weaver.unweave[ENode](w.weave(tree)) shouldBe tree
    w.unweave(Weaver.weave(tree)) shouldBe tree
  }

  test("enum with only singleton cases still encodes as a string") {
    val w = surfaceWeaver[Dir](Surface.of[Dir])
    w.toJson(Dir.Column) shouldBe "\"Column\""
    w.toJson(Dir.Column) shouldBe Weaver.toJson(Dir.Column)
    w.fromJson("\"Row\"") shouldBe Dir.Row
  }

  test("read a singleton case written as a bare string") {
    val w = surfaceWeaver[Expr](Surface.of[Expr])
    w.fromJson("\"Zero\"") shouldBe Expr.Zero
    Weaver.fromJson[Expr]("\"Zero\"") shouldBe Expr.Zero
    val e = intercept[Exception] {
      w.fromJson("\"Succ\"")
    }
    e.getMessage shouldContain "Unknown singleton 'Succ'"
  }

  test("encode a generic enum with its type arguments") {
    import GenericEnums.*
    val surface = Surface.of[Maybe[Point]]
    surface shouldMatch { case e: EnumSurface =>
      e.name shouldBe "Maybe[Point]"
      e.typeArgs.map(_.name) shouldBe Seq("Point")
      e.cases.map(_.name) shouldBe Seq("Just", "Empty")
    }
    val w    = surfaceWeaver[Maybe[Point]](surface)
    val json = w.toJson(Maybe.Just(Point(1, 2)))
    json shouldBe """{"@type":"Just","value":{"x":1,"y":2}}"""
    w.fromJson(json) shouldBe Maybe.Just(Point(1, 2))
    w.fromJson(w.toJson(Maybe.Empty)) shouldBe Maybe.Empty

    // Each type argument has its own surface
    val ints = surfaceWeaver[Maybe[Int]](Surface.of[Maybe[Int]])
    ints.fromJson(ints.toJson(Maybe.Just(3))) shouldBe Maybe.Just(3)
  }

  test("encode recursive generic enums and enums with several type parameters") {
    import GenericEnums.*
    val tree = Tree.Node(Tree.Leaf("a"), Tree.Node(Tree.Leaf("b"), Tree.Leaf("c")))
    val w    = surfaceWeaver[Tree[String]](Surface.of[Tree[String]])
    w.fromJson(w.toJson(tree)) shouldBe tree

    val o = surfaceWeaver[Outcome[String, Int]](Surface.of[Outcome[String, Int]])
    o.fromJson(o.toJson(Outcome.Failed("e"))) shouldBe Outcome.Failed("e")
    o.fromJson(o.toJson(Outcome.Done(1))) shouldBe Outcome.Done(1)
  }

  test("resolve the type arguments of enum cases with their own type parameters") {
    import GenericEnums.*
    val w = surfaceWeaver[Term[Int]](Surface.of[Term[Int]])
    w.fromJson(w.toJson(Term.Num(1))) shouldBe Term.Num(1)
    w.fromJson(w.toJson(Term.Pair(1, 2))) shouldBe Term.Pair(1, 2)
    // Its case can't be described, so it stays a plain surface
    Surface.of[Hidden[Int]] shouldMatch {
      case s if !s.isInstanceOf[EnumSurface] =>
    }
  }

  test("encode a generic enum with only singleton cases as a string") {
    import GenericEnums.*
    val w = surfaceWeaver[Measure[Int]](Surface.of[Measure[Int]])
    w.toJson(Measure.Meter) shouldBe "\"Meter\""
    w.fromJson("\"Meter\"") shouldBe Measure.Meter
  }

end SurfaceEnumWeaverTest
