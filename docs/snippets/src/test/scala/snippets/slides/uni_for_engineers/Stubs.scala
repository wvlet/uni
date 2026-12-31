/* Names the JVM code of slides/uni-for-engineers uses without defining them. */
package snippets.slides.uni_for_engineers

import wvlet.uni.cloud.parquet.{ParquetDatasetWriteOptions, ParquetWriteMode}
import wvlet.uni.http.{HttpAsyncClient, HttpSyncClient}
import wvlet.uni.http.rpc.{RPCClient, RPCRouter}
import wvlet.uni.rx.Rx
import wvlet.uni.weaver.Weaver
import java.time.LocalDate

// RPC. Nothing stands in for an instance of a trait that a slide defines
def impl: Nothing                 = ???
def WeatherServiceImpl(): Nothing = ???

case class Order(id: String) derives Weaver
trait OrderService:
  def track(id: String): Order

// Stands in for the client that sbt-uni generates from the trait
object OrderServiceClient:
  class SyncClient(http: HttpSyncClient) extends OrderService:
    private val rpc              = RPCClient.of[OrderService].newSyncClient(http)
    def track(id: String): Order = rpc.call("track", id)

  class AsyncClient(http: HttpAsyncClient):
    private val rpc                  = RPCClient.of[OrderService].newAsyncClient(http)
    def track(id: String): Rx[Order] = rpc.call("track", id)

def orders: OrderService = ???
def router: RPCRouter    = ???
val serverUrl            = "http://localhost:8080"

case class User(id: String, name: String) derives Weaver
case class CreateUserRequest(name: String) derives Weaver

// Cloud data
case class Visit(id: Long, page: String) derives Weaver
val day    = LocalDate.parse("2026-11-20")
val rows   = Seq(Visit(1, "/"))
val append = ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)
val token  = "secret"
val uri    = "http://localhost:8080"

// Rx
val query                                 = Rx.variable("")
def search(text: String): Rx[Seq[String]] = Rx.single(Seq(text))
val stream: Rx[Int]                       = Rx.fromSeq(Seq(1, 2))
val request: Rx[Int]                      = Rx.single(1)
val requests: Rx[Int]                     = Rx.fromSeq(Seq(1, 2))
def send(r: Int): Rx[String]              = Rx.single(r.toString)
def cached(r: Int): Rx[String]            = Rx.single("cached")
def show(v: Any): Unit                    = ()
def warn(e: Throwable): Unit              = ()
def done(): Unit                          = ()
def alert(e: Throwable): Unit             = ()
def reply(v: Any): Unit                   = ()
def refuse(e: Throwable): Unit            = ()

// Control flow
def callExternalService(): String       = "ok"
val id                                  = 1
val urls                                = Seq("https://example.com")
def loadUser(id: Int): String           = "user"
def loadOrders(id: Int): Seq[String]    = Nil
def fetch(url: String): String          = url
def fetch(id: Int): Int                 = id
def fetchFromPrimary(): String          = "primary"
def fetchFromReplica(): String          = "replica"
def openConnection(): AutoCloseable     = () => ()
def use(connection: AutoCloseable): Int = 0
