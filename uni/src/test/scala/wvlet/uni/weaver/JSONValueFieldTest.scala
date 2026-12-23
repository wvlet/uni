package wvlet.uni.weaver

import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.surface.Surface
import wvlet.uni.test.UniTest

object JSONValueFieldTest:
  case class Doc(id: Long, doc: JSONValue) derives Weaver
  case class OptDoc(id: Long, doc: Option[JSONValue] = None) derives Weaver
  case class Docs(docs: Seq[JSONValue], byName: Map[String, JSONValue]) derives Weaver
  // No Weaver of its own, so it goes through Weaver.fromSurface
  case class Plain(doc: JSONValue, opt: Option[JSONValue])
  case class Narrow(o: JSONObject, a: Option[JSONArray]) derives Weaver
  case class InEither(r: Either[String, JSONObject]) derives Weaver
  case class Outer(plain: Plain) derives Weaver

class JSONValueFieldTest extends UniTest:
  import JSONValueFieldTest.*

  private val values: Seq[JSONValue] = Seq(
    JSON.parse("""{"a":1,"b":[true,null,"x",1.5],"c":{"d":{}}}"""),
    JSON.parse("[1,[2]]"),
    JSONString("s"),
    JSONLong(1L),
    JSONDouble(1.5),
    JSONBoolean(true),
    JSONObject.empty
  )

  test("round-trip a JSONValue field") {
    (values :+ JSONNull()).foreach { v =>
      val d = Doc(1, v)
      Weaver.toJson(d) shouldBe s"""{"id":1,"doc":${v.toJSON}}"""
      Weaver.fromJson[Doc](Weaver.toJson(d)) shouldBe d
      Weaver.unweave[Doc](Weaver.weave(d)) shouldBe d
    }
  }

  test("round-trip an Option[JSONValue] field") {
    (values.map(Some(_)) :+ None).foreach { v =>
      val d = OptDoc(1, v)
      Weaver.fromJson[OptDoc](Weaver.toJson(d)) shouldBe d
      Weaver.unweave[OptDoc](Weaver.weave(d)) shouldBe d
    }
    Weaver.fromJson[OptDoc]("""{"id":1,"doc":null}""") shouldBe OptDoc(1, None)
  }

  test("round-trip JSONValue in collections") {
    val d = Docs(values, Map("k" -> values.head))
    Weaver.fromJson[Docs](Weaver.toJson(d)) shouldBe d
  }

  test("round-trip JSONValue through Weaver.fromSurface") {
    val d = Outer(Plain(values.head, Some(values(1))))
    Weaver.fromJson[Outer](Weaver.toJson(d)) shouldBe d
    Weaver.fromSurfaceOpt(Surface.of[Plain]).isDefined shouldBe true
  }

  test("round-trip JSONObject and JSONArray fields as plain JSON") {
    val d = Narrow(JSONObject(Seq("a" -> JSONLong(1))), Some(JSONArray(IndexedSeq(JSONLong(1)))))
    Weaver.toJson(d) shouldBe """{"o":{"a":1},"a":[1]}"""
    Weaver.fromJson[Narrow](Weaver.toJson(d)) shouldBe d
    Weaver.fromJson[Narrow]("""{"o":{},"a":null}""") shouldBe Narrow(JSONObject.empty, None)
    intercept[IllegalArgumentException] {
      Weaver.fromJson[Narrow]("""{"o":[1]}""")
    }.getMessage shouldContain "Expected a JSON object"
  }

  test("round-trip JSONObject inside Either") {
    val d = InEither(Right(JSONObject(Seq("a" -> JSONLong(1)))))
    Weaver.fromJson[InEither](Weaver.toJson(d)) shouldBe d
  }

  test("write a null JSONValue as null") {
    Weaver.toJson(Doc(1, null)) shouldBe """{"id":1,"doc":null}"""
  }

end JSONValueFieldTest
