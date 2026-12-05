package wvlet.uni.util

import wvlet.uni.test.UniTest

import java.util.UUID

class UUIDv4Test extends UniTest:

  test("newUUID returns a version 4 UUID with the IETF variant") {
    val u = UUIDv4.newUUID()
    u.version() shouldBe 4
    u.variant() shouldBe 2
  }

  test("newUUID round-trips through its string form") {
    val u = UUIDv4.newUUID()
    UUID.fromString(u.toString) shouldBe u
  }

  test("newUUID returns distinct values") {
    val ids = (0 until 1000).map(_ => UUIDv4.newUUID()).toSet
    ids.size shouldBe 1000
  }
