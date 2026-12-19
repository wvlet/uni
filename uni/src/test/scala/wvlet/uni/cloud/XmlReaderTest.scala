package wvlet.uni.cloud

import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

/** Responses from a hostile S3-compatible endpoint fail with CloudException */
class XmlReaderTest extends UniTest:

  private def rejects(xml: String, message: String): Unit =
    intercept[CloudException](XmlReader.parse(xml)).getMessage shouldContain message

  test("deep nesting fails before the stack overflows") {
    rejects("<a>" * 100_000, "nest deeper than 512")
    val limit = XmlReader.MaxDepth
    val ok    = XmlReader.parse("<a>" * limit + "x" + "</a>" * limit)
    Iterator.iterate(ok)(_.children.head).drop(limit - 1).next().text shouldBe "x"
    rejects("<a>" * (limit + 1) + "</a>" * (limit + 1), "nest deeper than 512")
  }

  test("input that ends inside a tag fails with CloudException") {
    Seq("<a", "<a ", "<a/", "<a x", "<a x=", "<a x='1'", "<a>", "<a><b", "<a></a", "<").foreach {
      xml =>
        intercept[CloudException](XmlReader.parse(xml))
    }
  }

  test("random text fails with CloudException only") {
    val chars = Gen.oneOf('<', '>', '/', '!', '?', '-', '[', ']', '=', '"', '&', ';', '#', 'a', ' ')
    forAll(Gen.stringOf(chars)) { (s: String) =>
      try
        XmlReader.parse(s)
      catch
        case _: CloudException =>
    }
  }

end XmlReaderTest
