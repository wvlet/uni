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

  case class Node(id: Int, next: Option[Node], label: String = tag)
  type NodeName = Node

  case class Tree[A](value: A, children: List[Tree[A]])

  // Types that refer to each other, and to a recursive type outside this class
  case class Ping(pong: Option[Pong])
  case class Pong(ping: Option[Ping], node: Node)

  enum Expr[+A]:
    case Const(value: A)
    case Neg(e: Expr[A])
    case Zero

  private enum Hidden[+A]:
    case One(a: A)
    case None0

  def hiddenSurface: Surface = Surface.of[Hidden[Int]]
  def maybeSurface: Surface  = Surface.of[Maybe[Int]]
  def nodeSurface: Surface   = Surface.of[Node]

  class Service:
    def find(node: Node = Node(0, None)): Option[Node] = Some(node)

  def serviceMethods: Seq[MethodSurface] = Surface.methodsOf[Service]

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
  def subNode: Surface    = Surface.of[Node]
  def subExpr: Surface    = Surface.of[Expr[Int]]
  def subSurface: Surface = Surface.of[Inner[Int]]

class InnerClassCycle:
  case class N(m: Option[M])
  case class M(n: Option[N])

object InnerClassStatic extends InnerClassCycle

// Recursive, and not nested in an instance itself
case class InnerClassHolder(n: InnerClassStatic.N, next: Option[InnerClassHolder])
case class InnerClassPair(holder: InnerClassHolder, m: InnerClassStatic.M)

class InnerClassOut(val tag: String):
  case class Leaf(label: String = tag)
  class In:
    case class N(leaf: Leaf)

  // The class around it is also its superclass
  class Extending(t: String) extends InnerClassOut(t):
    case class N(leaf: InnerClassOut.this.Leaf)

class InnerClassOutSub(val a: InnerClassOut) extends InnerClassOut("sub"):
  val in: a.In = a.In()

trait InnerClassApi:
  def f(o: InnerClassOuter): o.Maybe[Int]
  def g(o: InnerClassOuter): o.Item

case class InnerClassTree[A](value: A, children: List[InnerClassTree[A]])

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
  }

  test("a generic enum nested in an instance lists its cases") {
    def check(s: Surface, outer: InnerClassOuter): Unit =
      s.name shouldBe "Maybe[Int]"
      s shouldMatch { case e: EnumSurface =>
        e.typeArgs shouldBe Seq(Primitive.Int)
        e.cases.map(_.name) shouldBe Seq("Just", "Nope")
        e.cases(0) shouldMatch { case EnumCase.Parameterized(_, just) =>
          just.params.map(p => p.name -> p.surface.name) shouldBe Seq("a" -> "Int")
          (create(just, 1) == outer.Maybe.Just(1)) shouldBe true
        }
        e.cases(1) shouldMatch { case EnumCase.Singleton(_, value) =>
          (value == outer.Maybe.Nope) shouldBe true
        }
      }
    for tag <- Seq("x", "y") do
      val outer = InnerClassOuter(tag)
      check(Surface.of[outer.Maybe[Int]], outer)
      check(outer.maybeSurface, outer)
    // Not reachable from other code, so it keeps a plain surface
    InnerClassOuter("x").hiddenSurface.isInstanceOf[EnumSurface] shouldBe false
    Surface.of[InnerClassOuter#Maybe[Int]].isInstanceOf[EnumSurface] shouldBe false
  }

  test("a recursive generic enum nested in an instance") {
    for tag <- Seq("x", "y") do
      val outer = InnerClassOuter(tag)
      Surface.of[outer.Expr[Int]] shouldMatch { case e: EnumSurface =>
        e.cases(1) shouldMatch { case EnumCase.Parameterized("Neg", neg) =>
          Surface.resolve(neg.params.head.surface) shouldBeTheSameInstanceAs e
        }
        val const = e.cases.head.asInstanceOf[EnumCase.Parameterized].surface
        (create(const, 1) == outer.Expr.Const(1)) shouldBe true
      }
  }

  test("a recursive type belongs to its own instance") {
    val x = InnerClassOuter("x")
    val y = InnerClassOuter("y")
    // Both surfaces exist before either is used
    val surfaces = Seq(
      (Surface.of[x.Node], x),
      (Surface.of[y.Node], y),
      (Surface.of[y.NodeName].dealias, y),
      (x.nodeSurface, x),
      (y.nodeSurface, y),
      (Surface.of[Option[x.Node]].typeArgs.head, x),
      (Surface.of[Seq[y.Node]].typeArgs.head, y)
    )
    for (s, outer) <- surfaces do
      // The type, and the reference to itself inside it
      for node <- Seq(s, s.params(1).surface.typeArgs.head) do
        node.name shouldBe "Node"
        node.params(2).getDefaultValue shouldBe Some(outer.tag)
        (create(node, 1, None, "a") == outer.Node(1, None, "a")) shouldBe true
  }

  test("generic and mutually recursive types belong to their own instance") {
    for tag <- Seq("x", "y") do
      val outer = InnerClassOuter(tag)
      val tree  = Surface.of[outer.Tree[Int]]
      val child = tree.params(1).surface.typeArgs.head
      child.name shouldBe "Tree[Int]"
      (create(child, 1, Nil) == outer.Tree(1, Nil)) shouldBe true
      val ping = Surface.of[outer.Ping]
      val pong = ping.params(0).surface.typeArgs.head
      val back = pong.params(0).surface.typeArgs.head
      (create(back, None) == outer.Ping(None)) shouldBe true
      pong.params(1).surface.params(2).getDefaultValue shouldBe Some(tag)
  }

  test("two instances in one surface") {
    val x     = InnerClassOuter("x")
    val y     = InnerClassOuter("y")
    val pair  = Surface.of[(x.Node, y.Node)]
    val inner = pair.typeArgs.map(_.params(1).surface.typeArgs.head)
    inner.map(_.params(2).getDefaultValue) shouldBe Seq(Some("x"), Some("y"))
  }

  test("a recursive type outside, applied to a nested type") {
    for tag <- Seq("x", "y") do
      val outer = InnerClassOuter(tag)
      val s     = Surface.of[InnerClassTree[outer.Node]]
      val child = s.params(1).surface.typeArgs.head
      child.params(0).surface.params(2).getDefaultValue shouldBe Some(tag)
  }

  test("a recursive type that holds one nested in an object") {
    // The second call finds InnerClassHolder in the cache
    for _ <- 0 until 2 do
      val s = Surface.of[InnerClassPair]
      val n = s.params(1).surface.params(0).surface.typeArgs.head
      n.params.map(_.name) shouldBe Seq("m")
      s.params(0).surface.params(1).surface.typeArgs.head.params.size shouldBe 2
  }

  test("a field type belongs to the instance around its class") {
    val sub  = InnerClassOutSub(InnerClassOut("a"))
    val leaf = Surface.of[sub.in.N].params.head.surface
    leaf.params.map(_.name) shouldBe Seq("label")
    leaf.params.head.getDefaultValue shouldNotBe Some("sub")
    val out = InnerClassOut("out")
    val ext = out.Extending("ext")
    Surface.of[ext.N].params.head.surface.params.head.getDefaultValue shouldBe Some("out")
  }

  test("types nested in a method parameter") {
    val methods = Surface.methodsOf[InnerClassApi]
    val f       = methods.find(_.name == "f").get
    f.returnType.name shouldBe "Maybe[Int]"
    val item = methods.find(_.name == "g").get.returnType
    item.params.map(_.name) shouldBe Seq("id", "name")
    item.objectFactory shouldBe None
  }

  test("recursive types of a superclass") {
    val sub  = InnerClassSub()
    val node = sub.subNode.params(1).surface.typeArgs.head
    node.params(2).getDefaultValue shouldBe Some("sub")
    (create(node, 1, None, "a") == sub.Node(1, None, "a")) shouldBe true
    sub.subExpr shouldMatch { case e: EnumSurface =>
      e.cases(1) shouldMatch { case EnumCase.Parameterized("Neg", neg) =>
        Surface.resolve(neg.params.head.surface) shouldBeTheSameInstanceAs e
      }
    }
  }

  test("methods that use recursive nested types belong to their own instance") {
    for tag <- Seq("x", "y") do
      val outer = InnerClassOuter(tag)
      val all   = Surface.methodsOf[outer.Service] ++ outer.serviceMethods
      all.size shouldBe 2
      for m <- all do
        val node = m.args.head.surface
        node.params(2).getDefaultValue shouldBe Some(tag)
        node.params(1).surface.typeArgs.head.params(2).getDefaultValue shouldBe Some(tag)
        val service = outer.Service()
        m.args.head.getMethodArgDefaultValue(service) shouldBe Some(outer.Node(0, None))
        m.call(service, outer.Node(1, None)) shouldBe Some(outer.Node(1, None))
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
