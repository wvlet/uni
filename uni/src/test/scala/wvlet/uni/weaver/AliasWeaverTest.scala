package wvlet.uni.weaver

import wvlet.uni.http.Request
import wvlet.uni.http.router.Endpoint
import wvlet.uni.http.router.Router
import wvlet.uni.http.router.RouterHandler
import wvlet.uni.http.HttpMethod
import wvlet.uni.surface.Alias
import wvlet.uni.surface.Surface
import wvlet.uni.surface.Zero
import wvlet.uni.test.UniTest

object AliasWeaverTest:
  enum Color:
    case Red,
      Green

  enum Shape:
    case Dot
    case Circle(r: Int)

  enum Maybe[+A]:
    case Nope
    case Just(a: A)

  case class Point(x: Int, y: Int)

  type OptInt     = Option[Int]
  type OptIntName = OptInt
  type OptPoint   = Option[Point]
  type ColorName  = Color
  type ShapeName  = Shape
  type MaybeInt   = Maybe[Int]
  type IntArray   = Array[Int]
  type ByteArray  = Array[Byte]
  type Ints       = Seq[Int]
  type PointName  = Point
  type Opt[A]     = Option[A]

  type NextNode = Option[Node]
  case class Node(id: Int, next: NextNode)

  type TreeName = Tree
  case class Tree(id: Int, children: List[TreeName])

  case class Fields(
      opt: OptInt,
      optName: OptIntName,
      color: ColorName,
      shape: ShapeName,
      maybe: MaybeInt,
      ints: Ints,
      point: PointName,
      nested: Seq[ColorName],
      generic: Opt[ColorName]
  )

  case class DirectFields(
      opt: Option[Int],
      optName: Option[Int],
      color: Color,
      shape: Shape,
      maybe: Maybe[Int],
      ints: Seq[Int],
      point: Point,
      nested: Seq[Color],
      generic: Option[Color]
  )

  opaque type OpaqueOpt = Option[Int]
  object OpaqueOpt:
    def apply(v: Option[Int]): OpaqueOpt = v
    // Here the compiler sees through the opaque type
    def innerSurface: Surface = Surface.of[OpaqueOptName]

  type OpaqueOptName = OpaqueOpt

  opaque type OpaqueInt = Int
  object OpaqueInt:
    def apply(v: Int): OpaqueInt = v

  type OpaqueIntName = OpaqueInt

  class Controller:
    @Endpoint(HttpMethod.GET, "/point")
    def point: OptPoint = Some(Point(1, 2))

    @Endpoint(HttpMethod.GET, "/none")
    def none: OptPoint = None

end AliasWeaverTest

class AliasWeaverTest extends UniTest:
  import AliasWeaverTest.*

  private def weaverOf(s: Surface): Weaver[Any] = Weaver.fromSurface(s).asInstanceOf[Weaver[Any]]

  test("a type alias uses the weaver of its target") {
    val cases = Seq(
      (Surface.of[OptInt], Surface.of[Option[Int]], Some(1)),
      (Surface.of[OptInt], Surface.of[Option[Int]], None),
      (Surface.of[OptIntName], Surface.of[Option[Int]], Some(1)),
      (Surface.of[ColorName], Surface.of[Color], Color.Green),
      (Surface.of[ShapeName], Surface.of[Shape], Shape.Circle(3)),
      (Surface.of[MaybeInt], Surface.of[Maybe[Int]], Maybe.Just(3)),
      (Surface.of[Ints], Surface.of[Seq[Int]], Seq(1, 2)),
      (Surface.of[PointName], Surface.of[Point], Point(1, 2))
    )
    cases.foreach { (alias, target, value) =>
      alias.isAlias shouldBe true
      weaverOf(alias) shouldBeTheSameInstanceAs weaverOf(target)
      val packed = weaverOf(alias).weave(value)
      weaverOf(alias).unweave(packed) shouldBe value
    }
  }

  test("a type alias of an array uses the weaver of the array") {
    val config = WeaverConfig().withPackBytesAsBinary(true)
    val ints   = weaverOf(Surface.of[IntArray])
    ints.unweave(ints.weave(Array(1, 2))).asInstanceOf[Array[Int]].toSeq shouldBe Seq(1, 2)
    val bytes  = Array[Byte](1, 2)
    val packed = weaverOf(Surface.of[ByteArray]).weave(bytes, config)
    packed.toSeq shouldBe weaverOf(Surface.of[Array[Byte]]).weave(bytes, config).toSeq
    weaverOf(Surface.of[ByteArray]).unweave(packed).asInstanceOf[Array[Byte]].toSeq shouldBe
      bytes.toSeq
  }

  test("fields typed with an alias encode like fields of the target types") {
    val v = Fields(
      Some(1),
      None,
      Color.Red,
      Shape.Circle(2),
      Maybe.Just(3),
      Seq(4),
      Point(5, 6),
      Seq(Color.Green),
      Some(Color.Red)
    )
    val direct = DirectFields(
      v.opt,
      v.optName,
      v.color,
      v.shape,
      v.maybe,
      v.ints,
      v.point,
      v.nested,
      v.generic
    )
    val w = weaverOf(Surface.of[Fields])
    w.toJson(v) shouldBe weaverOf(Surface.of[DirectFields]).toJson(direct)
    w.fromJson(w.toJson(v)) shouldBe v
  }

  test("a recursive type can refer to itself through an alias") {
    val node = Node(1, Some(Node(2, None)))
    val w    = weaverOf(Surface.of[Node])
    w.unweave(w.weave(node)) shouldBe node
    val next = weaverOf(Surface.of[NextNode])
    next.unweave(next.weave(node.next)) shouldBe node.next
    val tree = Tree(1, List(Tree(2, Nil)))
    val t    = weaverOf(Surface.of[Tree])
    t.unweave(t.weave(tree)) shouldBe tree
    val name = weaverOf(Surface.of[TreeName])
    name.unweave(name.weave(tree)) shouldBe tree
  }

  test("the zero of an alias of a collection is empty") {
    Zero.zeroOf(Surface.of[Ints]) shouldBe Seq.empty
  }

  test("an opaque type is not treated as the type behind it") {
    Seq(
      Surface.of[OpaqueOpt],
      Surface.of[OpaqueOptName],
      OpaqueOpt.innerSurface,
      Surface.of[OpaqueInt],
      Surface.of[OpaqueIntName]
    ).foreach { s =>
      s shouldMatch { case a: Alias =>
        a.isOpaque shouldBe true
      }
      Surface.resolveAlias(s) shouldBeTheSameInstanceAs s
    }
    // No option weaver, as before
    Weaver.fromSurfaceOpt(Surface.of[OpaqueOpt]) shouldBe None
    Weaver.fromSurfaceOpt(Surface.of[OpaqueOptName]) shouldBe None
    weaverOf(Surface.of[OpaqueInt]).toJson(OpaqueInt(1)) shouldBe "1"
  }

  test("a route that returns an alias of an option answers with the value") {
    val router  = Router.of[Controller]
    val handler = RouterHandler(router)
    handler
      .handle(Request.get("/point"))
      .flatMap { r =>
        r.contentAsString shouldBe Some("""{"x":1,"y":2}""")
        handler.handle(Request.get("/none"))
      }
      .map(r => r.statusCode shouldBe 204)
  }

end AliasWeaverTest
