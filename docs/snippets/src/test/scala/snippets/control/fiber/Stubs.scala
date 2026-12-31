/* Names the fiber.md snippets use without defining them. */
package snippets.control.fiber

import java.sql.Connection

case class User(id: Int)
case class Order(id: Int)

val id: Int             = 1
val pageIds: Seq[Int]   = Seq(1, 2, 3)
val chunks: Seq[String] = Seq("a", "b")
val sql: String         = "select 1"

def conn: Connection                = throw UnsupportedOperationException("compile only")
def readPage(id: Int): String       = s"page ${id}"
def loadUser(id: Int): User         = User(id)
def loadOrders(id: Int): Seq[Order] = Seq(Order(id))
def fetchFromPrimary(): String      = "primary"
def fetchFromReplica(): String      = "replica"
def process(chunk: String): Unit    = ()
