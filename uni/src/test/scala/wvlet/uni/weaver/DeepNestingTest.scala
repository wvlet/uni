package wvlet.uni.weaver

import wvlet.uni.weaver.codec.JSONValueWeaver
import wvlet.uni.msgpack.spi.{ErrorCode, MessageException, MessagePack, MsgPack}
import wvlet.uni.surface.Surface
import wvlet.uni.test.UniTest

object DeepNestingTest:
  case class Chain(next: Option[Chain]) derives Weaver
  case class Tree(children: Seq[Tree]) derives Weaver
  case class Dict(entries: Map[String, Dict]) derives Weaver
  case class Pair(both: Option[(Pair, Int)]) derives Weaver
  case class Alt(either: Option[Either[Alt, Int]]) derives Weaver
  enum Expr derives Weaver:
    case Leaf(value: Int)
    case Neg(expr: Expr)

  // Has no derived weaver, so its weaver is built from its Surface
  case class Plain(next: Option[Plain])

/**
  * Deeply nested MessagePack from an untrusted peer must fail with an exception that callers can
  * catch, not a StackOverflowError
  */
class DeepNestingTest extends UniTest:
  import DeepNestingTest.*

  private val Deep = 200000
  private val Max  = MessageException.MaxNestingDepth

  /** `levels` times `open`, which leaves one value to write, then nil */
  private def nested(levels: Int, open: Array[Byte]): MsgPack =
    val out = new Array[Byte](open.length * levels + 1)
    for i <- 0 until levels do
      System.arraycopy(open, 0, out, i * open.length, open.length)
    out(out.length - 1) = 0xc0.toByte
    out

  private def pack(f: wvlet.uni.msgpack.spi.Packer => Unit): Array[Byte] =
    val p = MessagePack.newPacker()
    f(p)
    p.toByteArray

  private val array    = pack(_.packArrayHeader(1))
  private val mapValue = pack { p =>
    p.packMapHeader(1)
    p.packString("k")
  }

  // The nested value is the first element, so each level has one more value to skip on an error
  private val arrayWithTail = pack(_.packArrayHeader(2))

  private def field(name: String, more: Array[Byte] = Array.empty): Array[Byte] =
    pack { p =>
      p.packMapHeader(1)
      p.packString(name)
    } ++ more

  private val inputs: Seq[(String, Weaver[?], Array[Byte], Int)] = Seq(
    // name, weaver, one step of the nesting, and the arrays and maps in it
    ("Any in arrays", Weaver.anyWeaver, array, 1),
    ("Any in arrays with more elements", Weaver.anyWeaver, arrayWithTail, 1),
    ("Any in maps", Weaver.anyWeaver, mapValue, 1),
    ("JSONValue in arrays", JSONValueWeaver, array, 1),
    ("JSONValue in maps", JSONValueWeaver, mapValue, 1),
    ("a recursive Option", summon[Weaver[Chain]], field("next"), 1),
    ("a recursive Seq", summon[Weaver[Tree]], field("children", array), 2),
    ("a recursive Map", summon[Weaver[Dict]], field("entries", mapValue), 2),
    ("a recursive tuple", summon[Weaver[Pair]], field("both", arrayWithTail), 2),
    ("a recursive Either", summon[Weaver[Alt]], field("either", arrayWithTail), 2),
    ("a recursive enum", summon[Weaver[Expr]], field("expr"), 1),
    ("a weaver from a Surface", Weaver.fromSurface(Surface.of[Plain]), field("next"), 1)
  )

  for (name, weaver, step, _) <- inputs do
    test(s"refuse deep nesting: ${name}") {
      val e = intercept[MessageException] {
        weaver.unweave(nested(Deep, step))
      }
      e.errorCode shouldBe ErrorCode.TOO_DEEP_NESTING
    }

  test("read values nested as deep as the limit allows") {
    // An empty array ends the innermost level of a Tree
    def chain(n: Int): Chain = (1 until n).foldLeft(Chain(None))((c, _) => Chain(Some(c)))
    def tree(n: Int): Tree   = (1 until n).foldLeft(Tree(Nil))((c, _) => Tree(Seq(c)))
    def expr(n: Int): Expr   = (1 until n).foldLeft(Expr.Leaf(1))((c, _) => Expr.Neg(c))
    val c                    = chain(Max)
    Weaver.unweave[Chain](Weaver.weave(c)) shouldBe c
    val t = tree(Max / 2)
    Weaver.unweave[Tree](Weaver.weave(t)) shouldBe t
    val x = expr(100)
    Weaver.unweave[Expr](Weaver.weave(x)) shouldBe x
    Weaver.anyWeaver.unweave(nested(Max, array)) shouldNotBe null
    Weaver.fromJson[Chain](Weaver.toJson(c)) shouldBe c
  }

end DeepNestingTest
