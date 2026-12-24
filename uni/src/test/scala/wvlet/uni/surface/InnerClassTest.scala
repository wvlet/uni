package wvlet.uni.surface

import wvlet.uni.test.UniTest

class InnerClassOuter(val tag: String):
  class Plain(val n: Int):
    def outerTag: String = tag

  class Inner[A](val a: A):
    def outerTag: String = tag

  case class Item(id: Int, name: String = "x")

  enum Color:
    case Red,
      Blue

  enum Shape:
    case Circle(r: Int)
    case Empty

  enum Maybe[+A]:
    case Just(a: A)
    case Nope

  final class Code private (val value: String)
  object Code:
    def unapply(s: String): Option[Code] = Some(Code(s))

  object Holder:
    case class Held(id: Int = 5)
    type HeldAlias = Held

  def heldSurface: Surface = Surface.of[Holder.HeldAlias]

  type IntInner   = Inner[Int]
  type ColorAlias = Color

  case class Paint(color: Color, item: Item, items: Seq[Item])

  // Types that wrap a reference to a nested type
  case class Wrapped(
      red: Color.Red.type,
      color: Color @unchecked,
      item: Item @unchecked,
      projected: InnerClassOuter#Color
  )

  def wrappedSurface: Surface = Surface.of[Wrapped]

  class Middle(val m: Int):
    class Deep(val d: Int):
      def outerTag: String = s"${tag}${m}"

  def plainSurface: Surface             = Surface.of[Plain]
  def innerSurface: Surface             = Surface.of[Inner[Int]]
  def fromLambda: () => Surface         = () => Surface.of[this.Inner[Int]]
  def methodSurface: Seq[MethodSurface] = Surface.methodsOf[Plain]

end InnerClassOuter

class InnerClassSub extends InnerClassOuter("sub"):
  def subSurface: Surface = Surface.of[Inner[Int]]

trait InnerClassTrait:
  def tag: String
  class InTrait[A](val a: A):
    def outerTag: String = tag

  def inTraitSurface: Surface = Surface.of[InTrait[Int]]

class InnerClassTest extends UniTest:
  private def create(s: Surface, args: Any*): Any = s.objectFactory.get.newInstance(args)

  private val field = InnerClassOuter("field")

  test("a class nested in an instance") {
    val outer = InnerClassOuter("x")
    val s     = Surface.of[outer.Plain]
    s.params.map(p => p.name -> p.surface.name) shouldBe Seq("n" -> "Int")
    create(s, 1).asInstanceOf[outer.Plain].outerTag shouldBe "x"
    create(Surface.of[field.Plain], 1).asInstanceOf[field.Plain].outerTag shouldBe "field"
  }

  test("a generic class nested in an instance") {
    val outer = InnerClassOuter("x")
    val s     = Surface.of[outer.Inner[Int]]
    s.name shouldBe "Inner[Int]"
    s.params.map(p => p.name -> p.surface.name) shouldBe Seq("a" -> "Int")
    create(s, 1).asInstanceOf[outer.Inner[Int]].outerTag shouldBe "x"
  }

  test("a case class nested in an instance, and types that hold one") {
    val outer = InnerClassOuter("x")
    create(Surface.of[outer.Item], 1, "a") shouldBe outer.Item(1, "a")
    Surface.of[Seq[outer.Inner[Int]]].typeArgs.head.name shouldBe "Inner[Int]"
    Surface.of[Option[outer.Item]].typeArgs.head.params.map(_.name) shouldBe Seq("id", "name")
  }

  test("default values") {
    val outer = InnerClassOuter("x")
    Surface.of[outer.Item].params(1).getDefaultValue shouldBe Some("x")
    Surface.of[outer.Holder.Held].params.head.getDefaultValue shouldBe Some(5)
    create(Surface.of[outer.Holder.Held], 1) shouldBe outer.Holder.Held(1)
    outer.heldSurface.params.head.getDefaultValue shouldBe Some(5)
    create(outer.heldSurface, 1) shouldBe outer.Holder.Held(1)
  }

  test("enums nested in an instance") {
    val outer                             = InnerClassOuter("x")
    def of(s: Surface, name: String): Any =
      s match
        case e: EnumSurface =>
          e.stringExtractor(e.rawType, name).get
        case other =>
          fail(s"not an enum: ${other}")
    (of(Surface.of[outer.Color], "Blue") == outer.Color.Blue) shouldBe true
    (of(Surface.of[outer.Shape], "Empty") == outer.Shape.Empty) shouldBe true
    of(Surface.of[outer.Code], "c").asInstanceOf[outer.Code].value shouldBe "c"
    // A generic enum nested in an instance has no cases
    Surface.of[outer.Maybe[Int]].name shouldBe "Maybe[Int]"
  }

  test("an alias in an instance") {
    val outer = InnerClassOuter("x")
    Surface.of[outer.IntInner].dealias.params.map(_.name) shouldBe Seq("a")
  }

  test("a class without a known instance has no object factory") {
    val s = Surface.of[InnerClassOuter#Item]
    s.params.map(_.name) shouldBe Seq("id", "name")
    s.objectFactory shouldBe None
    Surface.of[InnerClassOuter#Inner[Int]].params.map(_.name) shouldBe Seq("a")
  }

  test("an enum without a known instance is a compile error") {
    val errors = scala.compiletime.testing.typeCheckErrors("Surface.of[InnerClassOuter#Color]")
    errors.map(_.message).mkString shouldContain "needs an instance of it"
  }

  test("fields whose types are nested in the same instance") {
    val outer = InnerClassOuter("x")
    val s     = Surface.of[outer.Paint]
    s.params.map(_.surface.name) shouldBe Seq("Color", "Item", "Seq[Item]")
    create(s.params(1).surface, 1, "a") shouldBe outer.Item(1, "a")
    s.params(1).surface.params(1).getDefaultValue shouldBe Some("x")
    s.params(2).surface.typeArgs.head.objectFactory.isDefined shouldBe true
    s.params(0).surface shouldMatch { case e: EnumSurface =>
      (e.stringExtractor(e.rawType, "Red") == Some(outer.Color.Red)) shouldBe true
    }
    Surface.of[outer.ColorAlias].dealias shouldMatch { case _: EnumSurface =>
    }
    create(Surface.of[outer.IntInner], 1).asInstanceOf[outer.Inner[Int]].outerTag shouldBe "x"
  }

  test("singleton, annotated, and projected types inside the outer class") {
    val s = InnerClassOuter("x").wrappedSurface
    s.params.map(_.name) shouldBe Seq("red", "color", "item", "projected")
    s.params(2).surface.objectFactory.isDefined shouldBe true
    s.params(2).surface.params(1).getDefaultValue shouldBe Some("x")
  }

  test("a class with a string extractor and no known instance") {
    Surface.of[Seq[InnerClassOuter#Code]].typeArgs.head.name shouldBe "Code"
  }

  test("a class nested in two instances") {
    val outer  = InnerClassOuter("x")
    val middle = outer.Middle(2)
    create(Surface.of[middle.Deep], 1).asInstanceOf[middle.Deep].outerTag shouldBe "x2"
  }

  test("a class nested in a trait") {
    val outer =
      new InnerClassTrait:
        def tag = "t"
    create(Surface.of[outer.InTrait[Int]], 1).asInstanceOf[outer.InTrait[Int]].outerTag shouldBe "t"
    create(outer.inTraitSurface, 1).asInstanceOf[outer.InTrait[Int]].outerTag shouldBe "t"
  }

  test("inside the outer class and its subclass") {
    val outer = InnerClassOuter("x")
    create(outer.plainSurface, 1).asInstanceOf[outer.Plain].outerTag shouldBe "x"
    create(outer.innerSurface, 1).asInstanceOf[outer.Inner[Int]].outerTag shouldBe "x"
    create(outer.fromLambda(), 1).asInstanceOf[outer.Inner[Int]].outerTag shouldBe "x"
    outer.methodSurface.map(_.name) shouldContain "outerTag"
    val sub = InnerClassSub()
    create(sub.subSurface, 1).asInstanceOf[sub.Inner[Int]].outerTag shouldBe "sub"
  }

  test("methods of a class nested in an instance") {
    val outer = InnerClassOuter("x")
    val m     = Surface.methodsOf[outer.Inner[Int]].find(_.name == "outerTag").get
    m.call(outer.Inner(1)) shouldBe "x"
  }

end InnerClassTest
