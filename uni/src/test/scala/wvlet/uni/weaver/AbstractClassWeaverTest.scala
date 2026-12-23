package wvlet.uni.weaver

import wvlet.uni.test.UniTest

object AbstractClassWeaverTest:
  abstract class Animal(val name: String)
  case class Dog(override val name: String, breed: String) extends Animal(name) derives Weaver
  case class Cat(override val name: String, color: String) extends Animal(name) derives Weaver
  case class Owner(name: String, pet: Option[Animal] = None) derives Weaver
end AbstractClassWeaverTest

class AbstractClassWeaverTest extends UniTest:
  import AbstractClassWeaverTest.*

  test("Weaver.of[Owner] derives even with non-sealed abstract field") {
    val w = summon[Weaver[Owner]]
    w shouldNotBe null
  }

  test("an abstract field without a Weaver writes {} and fails to read back") {
    val owner = Owner("Alice", Some(Dog("Rex", "Labrador")))
    val json  = Weaver.toJson(owner)
    json shouldContain "\"name\":\"Alice\""
    json shouldContain "\"pet\":{}"
    intercept[IllegalArgumentException] {
      Weaver.fromJson[Owner](json)
    }.getMessage shouldContain "Animal, which has no Weaver"
  }

  test("a null or missing abstract field reads as None") {
    Weaver.fromJson[Owner](Weaver.toJson(Owner("Alice"))) shouldBe Owner("Alice")
    Weaver.fromJson[Owner]("""{"name":"Alice"}""") shouldBe Owner("Alice")
  }

  test("Weaver.fromSurface for abstract Surface returns the empty-object fallback") {
    val w = Weaver.fromSurface(wvlet.uni.surface.Surface.of[Animal])
    w shouldNotBe null
  }

end AbstractClassWeaverTest
