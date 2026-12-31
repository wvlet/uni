/* Names the operators.md snippets use without defining them. */
package snippets.rx.operators

import wvlet.uni.log.Logger
import wvlet.uni.rx.Rx

class NetworkError                       extends Exception("disconnected")
class NetworkException(cause: Throwable) extends Exception(cause)

case class Page(id: String, title: String)

val stream: Rx[Int]                          = Rx.fromSeq(1 to 3)
val risky: Rx[Int]                           = Rx.exception(NetworkError())
val primary: Rx[Int]                         = risky
val fallbackStream: Rx[Int]                  = Rx.single(0)
val defaultValue: Int                        = 0
val clicks: Rx[Unit]                         = Rx.single(())
val pointer: Rx[(Int, Int)]                  = Rx.single((0, 0))
val query: Rx[String]                        = Rx.single("uni")
def search(q: String): Rx[Seq[String]]       = Rx.single(Seq(q))
val requests: Rx[String]                     = Rx.single("request")
def send(request: String): Rx[String]        = Rx.single("reply")
def cachedReply(request: String): Rx[String] = Rx.single("cached")
val expensive: Rx[Int]                       = Rx.single(1)
val state                                    = Rx.variable(Page("1", "Home"))
def processValue(v: Int): String             = v.toString
def handleError(e: Throwable): String        = e.getMessage
def render(v: Int): Unit                     = ()
val logger: Logger                           = Logger("snippets")
