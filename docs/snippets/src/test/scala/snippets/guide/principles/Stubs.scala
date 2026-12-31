package snippets.guide.principles

import wvlet.uni.http.{Http, HttpSyncClient, Request}

// Names that docs/guide/principles.md uses without defining
trait UserRepository
class PostgresUserRepository extends UserRepository
case class User(name: String)

class DatabasePool:
  def connect(): Unit = ()
  def close(): Unit   = ()

class NetworkError extends Exception

def httpClient: HttpSyncClient          = Http.client.newSyncClient
val request: Request                    = Request.get("https://example.com/")
def fetchData(i: Long): String          = s"data ${i}"
val text: String                        = ""
def parseConfig(text: String): String   = text
def start(config: String): Unit         = ()
def reportError(error: Throwable): Unit = ()
def riskyOperation(): Int               = 1
val fallbackValue: Int                  = 0
def handleResult(value: Int): Unit      = ()
