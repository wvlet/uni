/* Names the server.md snippets use without defining them. */
package snippets.http.server

import wvlet.uni.http.{Request, RxHttpFilter, RxHttpHandler, WebSocketHandler}

case class User(id: String, name: String)
case class Reply(text: String)
case class Project(id: String, name: String)

val msg: String        = "error"
val str: String        = "{}"
val apiKey: String     = "key"
val bytes: Array[Byte] = Array.emptyByteArray
val user: User         = User("1", "alice")

def request: Request              = Request.get("/users")
def authFilter: RxHttpFilter      = RxHttpFilter.identity
def api: RxHttpHandler            = ???
def chatHandler: WebSocketHandler = new WebSocketHandler {}

class Export extends AutoCloseable:
  def chunks: Iterator[Array[Byte]] = Iterator.empty
  override def close(): Unit        = ()

def openExport(): Export                                                       = Export()
def authenticate(request: Request): Option[User]                               = None
def isValid(token: String): Boolean                                            = true
def userOf(token: String): String                                              = token
def meter(request: Request, durationMillis: Long, bytesToUpstream: Long): Unit = ()
