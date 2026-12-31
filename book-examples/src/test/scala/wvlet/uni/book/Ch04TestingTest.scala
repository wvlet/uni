/* Compile-checked (and run) examples from Book Chapter 4 — Testing with UniTest.
 * This is a real UniTest suite, so it both compiles and runs in CI. */
package wvlet.uni.book

import wvlet.uni.design.Design
import wvlet.uni.test.UniTest

class Ch04TestingTest extends UniTest:
  test("adds two numbers") {
    val result = 2 + 3
    result shouldBe 5
  }

  test("a list contains a value") {
    Seq("a", "b", "c") shouldContain "b"
  }

  // Substitute, don't mock: take the real wiring and override one binding.
  class Database:
    def query(sql: String): Seq[String] = Seq("alice", "bob")

  class FakeDatabase extends Database:
    override def query(sql: String): Seq[String] = Seq("Alice")

  class UserService(db: Database):
    def listUsers(): Seq[String] = db.query("select name from users")

  private val appDesign = Design.newDesign.bindSingleton[Database].bindSingleton[UserService]

  addDesign(_ + appDesign + Design.newDesign.bindInstance[Database](FakeDatabase()))

  test("lists users via a Design override") { (users: UserService) =>
    users.listUsers() shouldBe Seq("Alice")
  }
