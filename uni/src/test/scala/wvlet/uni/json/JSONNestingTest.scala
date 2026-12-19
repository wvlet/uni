package wvlet.uni.json

import wvlet.uni.json.JSON.JSONArray
import wvlet.uni.msgpack.spi.MessagePack
import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen
import wvlet.uni.weaver.Weaver

class JSONNestingTest extends UniTest:
  import JSONScanner.MaxDepth

  // true opens an object, false an array; a sibling before the child exercises the comma states
  private def nested(kinds: Seq[Boolean], withSiblings: Boolean = false): String =
    val sb = StringBuilder()
    kinds.foreach { isObject =>
      if isObject then
        sb.append(
          if withSiblings then
            """{"s":1,"k":"""
          else
            """{"k":"""
        )
      else
        sb.append(
          if withSiblings then
            "[1,"
          else
            "["
        )
    }
    sb.append("0")
    kinds
      .reverseIterator
      .foreach(isObject =>
        sb.append(
          if isObject then
            '}'
          else
            ']'
        )
      )
    sb.result()

  end nested

  private def rejects(json: String): Unit =
    intercept[TooDeepNesting](JSON.parse(json))
    intercept[TooDeepNesting](JSON.parseAny(json))
    intercept[TooDeepNesting](MessagePack.fromJSON(json))

  test("documents at the depth limit parse, print, and convert") {
    for kinds <- Seq(Seq.fill(MaxDepth)(false), Seq.fill(MaxDepth)(true)) do
      val json = nested(kinds)
      val v    = JSON.parse(json)
      JSON.parse(v.toJSON) shouldBe v
      JSON.parseAny(JSON.format(v)) shouldBe v
      MessagePack.fromJSON(json).length > 0 shouldBe true
    Weaver.fromJson[Map[String, Any]](nested(Seq.fill(MaxDepth)(true))).size shouldBe 1
  }

  test("one level past the limit fails with TooDeepNesting") {
    rejects(nested(Seq.fill(MaxDepth + 1)(false)))
    rejects(nested(Seq.fill(MaxDepth + 1)(true)))
    intercept[TooDeepNesting](JSON.parseAny("[" * (MaxDepth + 1)))
  }

  test("a 200,000-level document fails fast instead of overflowing the stack later") {
    val e = intercept[TooDeepNesting](JSON.parse("[" * 200000 + "]" * 200000))
    e.getMessage.contains(s"${MaxDepth} levels") shouldBe true
    intercept[TooDeepNesting](Weaver.fromJson[Map[String, Any]]("""{"a":""" + "[" * 200000))
  }

  test("closing a container frees its level for siblings") {
    val siblings = (1 to 200)
      .map(_ => nested(Seq.fill(MaxDepth - 1)(false)))
      .mkString("[", ",", "]")
    JSON.parse(siblings) shouldMatch {
      case a: JSONArray if a.v.size == 200 =>
    }
    val trailing = "[" + "[[]]," * 1000 + "]"
    JSON.parse(trailing) shouldMatch {
      case a: JSONArray if a.v.size == 1000 =>
    }
  }

  test("parsing succeeds exactly when nesting stays within the limit") {
    val gen = Gen
      .chooseNum(1, MaxDepth + 64)
      .flatMap(depth => Gen.listOfN(depth, Gen.oneOf(true, false)))
      .zip(Gen.oneOf(true, false))
    forAll(gen) { (kinds: List[Boolean], withSiblings: Boolean) =>
      val json = nested(kinds, withSiblings)
      if kinds.size <= MaxDepth then
        val v = JSON.parseAny(json)
        JSON.parseAny(v.toJSON) shouldBe v
      else
        rejects(json)
    }
  }

end JSONNestingTest
