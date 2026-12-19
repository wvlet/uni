package wvlet.uni.text.yaml

import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen
import wvlet.uni.text.parser.TextParseException

class YAMLNestingTest extends UniTest:
  import YAMLParser.MaxDepth

  // Each form nests n collections around one scalar, so it has n + 1 nested nodes
  private def flowSeq(n: Int)    = "[" * n + "1" + "]" * n
  private def flowMap(n: Int)    = "{a: " * n + "1" + "}" * n
  private def compactSeq(n: Int) = "- " * n + "1"
  private def blockMap(n: Int)   = (0 until n).map(i => " " * i + "a:").mkString("\n") + " 1"
  private def blockSeq(n: Int)   = (0 until n).map(i => " " * (2 * i) + "-").mkString("\n") + " 1"
  private def forms(n: Int) = Seq(flowSeq(n), flowMap(n), compactSeq(n), blockMap(n), blockSeq(n))
  private val withinLimit   = MaxDepth - 1
  private def tooDeep(yaml: String) =
    intercept[TextParseException](YAML.parse(yaml)).getMessage shouldContain
      s"deeper than ${MaxDepth} levels"

  test("documents at the depth limit parse, resolve, and write back") {
    for yaml <- forms(withinLimit) do
      val v = YAML.parse(yaml)
      YAML.parse(YAML.writeStream(Seq(YAML.parseDocument(yaml)))) shouldBe v
      YAML.parseDocuments(yaml).size shouldBe 1
    YAML.fromYaml[Map[String, Any]]("x: " + flowMap(withinLimit - 1)).size shouldBe 1
  }

  test("one level past the limit fails with a parse error") {
    forms(MaxDepth).foreach(tooDeep)
    tooDeep("[" * MaxDepth)
    intercept[TextParseException](YAML.parseDocument(flowSeq(MaxDepth)))
  }

  test("a 100,000-level document fails fast instead of overflowing the stack") {
    tooDeep(flowSeq(100000))
    tooDeep(flowMap(100000))
    tooDeep(compactSeq(100000))
    tooDeep("[" * 100000)
    intercept[TextParseException](Frontmatter.parse("---\nx: " + flowSeq(100000) + "\n---\nbody"))
  }

  test("closing a collection frees its level for siblings") {
    val siblings = Seq.fill(100)(flowSeq(withinLimit - 2)).mkString("[", ", ", "]")
    YAML.parse(siblings).toJSON.length > 0 shouldBe true
    val entries = (0 until 100).map(i => s"k${i}: " + flowSeq(withinLimit - 2)).mkString("\n")
    YAML.parse(entries).toJSON.length > 0 shouldBe true
  }

  // Anchor k wraps `levels` brackets around an alias to anchor k - 1
  private def aliasChain(anchors: Int, levels: Int): String = (1 to anchors)
    .map { k =>
      val inner =
        if k == 1 then
          "1"
        else
          s"*a${k - 1}"
      s"- &a${k} " + "[" * levels + inner + "]" * levels
    }
    .mkString("\n")

  test("aliases cannot chain past the depth limit") {
    // 4 x 100 levels under the root sequence resolve within the limit
    val ok = YAML.parse(aliasChain(4, 100))
    ok.toJSON.length > 0 shouldBe true
    // 6 x 100 levels pass the parser's check but resolve deeper than the limit
    intercept[TextParseException](YAML.parse(aliasChain(6, 100))).getMessage shouldContain
      s"Aliases nest values deeper than ${MaxDepth} levels"
    intercept[TextParseException](YAML.parse(aliasChain(60, 500)))
  }

  test("a shallow anchor can be reused at any depth within the limit") {
    val yaml = "base: &b {x: 1}\nuse: " + "[" * (withinLimit - 3) + "*b" + "]" * (withinLimit - 3)
    YAML.parse(yaml).toJSON.length > 0 shouldBe true
    val over = "base: &b {x: 1}\nuse: " + "[" * (withinLimit - 1) + "*b" + "]" * (withinLimit - 1)
    intercept[TextParseException](YAML.parse(over))
  }

  private val opening = Map(true -> "{a: ", false -> "[")
  private val closing = Map(true -> "}", false -> "]")

  private def mixedFlow(isMap: List[Boolean]): String =
    isMap.map(opening).mkString + "1" + isMap.reverse.map(closing).mkString

  test("parsing succeeds exactly when nesting stays within the limit") {
    val gen = Gen.chooseNum(1, MaxDepth + 32).flatMap(n => Gen.listOfN(n, Gen.oneOf(true, false)))
    forAll(gen) { (kinds: List[Boolean]) =>
      val yaml = mixedFlow(kinds)
      if kinds.size < MaxDepth then
        YAML.parse(YAML.writeStream(Seq(YAML.parseDocument(yaml)))) shouldBe YAML.parse(yaml)
      else
        tooDeep(yaml)
    }
  }

end YAMLNestingTest
